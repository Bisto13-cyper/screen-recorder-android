package com.bisto.screenrecorder.core

import android.content.Context
import android.content.SharedPreferences

/**
 * A user-saved recording mode: a named snapshot of the recording settings
 * plus the V3 extras (touch indicator / watermark) that do not live on
 * [RecordingSettings] yet.
 *
 * Enum-valued settings are stored as their enum *names* ([audioSource],
 * [resolution], [quality], [watermarkPosition]) so this file has no
 * dependency on enums that are still being added, and so an unknown name
 * from a newer/older build degrades to a fallback instead of crashing.
 * The integrator validates [watermarkPosition] against its
 * WatermarkPosition enum (unknown name -> its own default).
 */
data class CustomMode(
    val id: String,
    val name: String,
    val audioSource: String,
    val resolution: String,
    val fps: Int,
    val quality: String,
    val countdownSec: Int,
    val overlayEnabled: Boolean,
    val facecamEnabled: Boolean,
    val touchIndicatorEnabled: Boolean,
    val watermarkEnabled: Boolean,
    val watermarkText: String,
    val watermarkPosition: String,
    val micGain: Float,
    val internalGain: Float,
    /** CaptureScope enum name; default keeps pre-1.4 modes valid. */
    val captureScope: String = CaptureScope.ENTIRE_SCREEN.name,
    /** BubbleMode enum name; default keeps pre-1.5 modes valid. */
    val bubbleMode: String = BubbleMode.AUTO_HIDE.name,
)

/**
 * Manual JSON codec for [CustomMode] lists. No org.json, so it runs in
 * plain JVM unit tests (same approach as [BookmarkStore]).
 *
 * [decode] never throws: null/blank/garbage input yields an empty list,
 * and individual bad entries (wrong types, missing/blank id or name,
 * syntactically broken object) are skipped while good entries around
 * them are kept. Missing optional fields fall back to the Tutorial-ish
 * defaults below; numeric fields are clamped to sane ranges. Duplicate
 * ids keep the first occurrence.
 */
object CustomModes {

    private const val MAX_MODES = 500

    fun encode(modes: List<CustomMode>): String =
        modes.joinToString(separator = ",", prefix = "[", postfix = "]") { m ->
            buildString {
                append('{')
                append("\"id\":\"").append(escapeJson(m.id)).append("\",")
                append("\"name\":\"").append(escapeJson(m.name)).append("\",")
                append("\"audioSource\":\"").append(escapeJson(m.audioSource)).append("\",")
                append("\"resolution\":\"").append(escapeJson(m.resolution)).append("\",")
                append("\"fps\":").append(m.fps).append(',')
                append("\"quality\":\"").append(escapeJson(m.quality)).append("\",")
                append("\"countdownSec\":").append(m.countdownSec).append(',')
                append("\"overlayEnabled\":").append(m.overlayEnabled).append(',')
                append("\"facecamEnabled\":").append(m.facecamEnabled).append(',')
                append("\"touchIndicatorEnabled\":").append(m.touchIndicatorEnabled).append(',')
                append("\"watermarkEnabled\":").append(m.watermarkEnabled).append(',')
                append("\"watermarkText\":\"").append(escapeJson(m.watermarkText)).append("\",")
                append("\"watermarkPosition\":\"").append(escapeJson(m.watermarkPosition)).append("\",")
                append("\"micGain\":").append(jsonFloat(m.micGain)).append(',')
                append("\"internalGain\":").append(jsonFloat(m.internalGain)).append(',')
                append("\"captureScope\":\"").append(escapeJson(m.captureScope)).append("\",")
                append("\"bubbleMode\":\"").append(escapeJson(m.bubbleMode)).append("\"")
                append('}')
            }
        }

    fun decode(json: String?): List<CustomMode> {
        if (json.isNullOrBlank()) return emptyList()
        val result = mutableListOf<CustomMode>()
        val seenIds = mutableSetOf<String>()
        var i = 0
        while (i < json.length && result.size < MAX_MODES) {
            if (json[i] != '{') {
                i++
                continue
            }
            val end = matchingBrace(json, i)
            if (end < 0) {
                // Unterminated object: step inside it so a later,
                // well-formed entry can still be recovered.
                i++
                continue
            }
            val mode = try {
                parseModeObject(json.substring(i, end + 1))
            } catch (_: Throwable) {
                null
            }
            if (mode != null) {
                if (seenIds.add(mode.id)) result += mode
                i = end + 1
            } else {
                // Bad entry: rescan from just inside it rather than
                // skipping past it, so following good entries survive
                // even if this object's braces were unbalanced.
                i++
            }
        }
        return result
    }

    // ---- Internals ----

    private fun jsonFloat(value: Float): String =
        if (value.isFinite()) value.toString() else "1.0"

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

    /**
     * Parse one flat JSON object into a [CustomMode], or null if it is
     * not a usable mode. A field that is present with the wrong type
     * rejects the whole entry; a missing field uses its default.
     */
    private fun parseModeObject(obj: String): CustomMode? {
        val fields = JsonParser(obj).parseObject()
        val id = (fields["id"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val name = (fields["name"] as? String)?.takeIf { it.isNotBlank() } ?: return null

        fun stringField(key: String, default: String): String? = when (val v = fields[key]) {
            null -> default
            is String -> v
            else -> null
        }

        fun boolField(key: String, default: Boolean): Boolean? = when (val v = fields[key]) {
            null -> default
            is Boolean -> v
            else -> null
        }

        fun intField(key: String, default: Int, range: IntRange): Int? = when (val v = fields[key]) {
            null -> default
            is Double -> if (v.isFinite()) v.toInt().coerceIn(range) else null
            else -> null
        }

        fun floatField(key: String, default: Float): Float? = when (val v = fields[key]) {
            null -> default
            is Double -> if (v.isFinite()) v.toFloat().coerceIn(0f, 10f) else null
            else -> null
        }

        return CustomMode(
            id = id,
            name = name,
            audioSource = stringField("audioSource", AudioSource.BOTH.name) ?: return null,
            resolution = stringField("resolution", Resolution.P1080.name) ?: return null,
            fps = intField("fps", 30, 1..240) ?: return null,
            quality = stringField("quality", Quality.HIGH.name) ?: return null,
            countdownSec = intField("countdownSec", 3, 0..60) ?: return null,
            overlayEnabled = boolField("overlayEnabled", true) ?: return null,
            facecamEnabled = boolField("facecamEnabled", false) ?: return null,
            touchIndicatorEnabled = boolField("touchIndicatorEnabled", false) ?: return null,
            watermarkEnabled = boolField("watermarkEnabled", false) ?: return null,
            watermarkText = stringField("watermarkText", "") ?: return null,
            watermarkPosition = stringField("watermarkPosition", "BOTTOM_RIGHT") ?: return null,
            micGain = floatField("micGain", 1.0f) ?: return null,
            internalGain = floatField("internalGain", 1.0f) ?: return null,
            captureScope = stringField(
                "captureScope", CaptureScope.ENTIRE_SCREEN.name) ?: return null,
            bubbleMode = stringField(
                "bubbleMode", BubbleMode.AUTO_HIDE.name) ?: return null,
        )
    }

    /**
     * Minimal strict JSON parser for one object: values may be strings,
     * numbers (as [Double]), booleans, null, arrays or nested objects
     * (the latter two are parsed so unknown fields can be ignored, then
     * discarded by the caller). Throws [IllegalArgumentException] on any
     * malformed input, including trailing garbage.
     */
    private class JsonParser(private val text: String) {
        private var pos = 0

        fun parseObject(): Map<String, Any?> {
            skipWhitespace()
            val value = parseValue()
            skipWhitespace()
            if (pos != text.length) fail()
            @Suppress("UNCHECKED_CAST")
            return value as? Map<String, Any?> ?: fail()
        }

        private fun fail(): Nothing = throw IllegalArgumentException("bad JSON at $pos")

        private fun skipWhitespace() {
            while (pos < text.length && text[pos].isWhitespace()) pos++
        }

        private fun peek(): Char = if (pos < text.length) text[pos] else fail()

        private fun parseValue(): Any? {
            skipWhitespace()
            return when (peek()) {
                '{' -> parseObjectValue()
                '[' -> parseArrayValue()
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                else -> parseNumber()
            }
        }

        private fun parseObjectValue(): Map<String, Any?> {
            pos++ // '{'
            val map = mutableMapOf<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (peek() != '"') fail()
                val key = parseString()
                skipWhitespace()
                if (peek() != ':') fail()
                pos++
                map[key] = parseValue()
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> fail()
                }
            }
        }

        private fun parseArrayValue(): List<Any?> {
            pos++ // '['
            val list = mutableListOf<Any?>()
            skipWhitespace()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                list += parseValue()
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> fail()
                }
            }
        }

        private fun parseString(): String {
            pos++ // opening quote
            val out = StringBuilder()
            while (pos < text.length) {
                val ch = text[pos]
                when {
                    ch == '"' -> {
                        pos++
                        return out.toString()
                    }
                    ch == '\\' -> {
                        if (pos + 1 >= text.length) fail()
                        when (text[pos + 1]) {
                            '"' -> { out.append('"'); pos += 2 }
                            '\\' -> { out.append('\\'); pos += 2 }
                            '/' -> { out.append('/'); pos += 2 }
                            'n' -> { out.append('\n'); pos += 2 }
                            'r' -> { out.append('\r'); pos += 2 }
                            't' -> { out.append('\t'); pos += 2 }
                            'b' -> { out.append('\b'); pos += 2 }
                            'f' -> { out.append('\u000C'); pos += 2 }
                            'u' -> {
                                if (pos + 6 > text.length) fail()
                                val code = text.substring(pos + 2, pos + 6)
                                    .toIntOrNull(16) ?: fail()
                                // Appending each UTF-16 unit as-is means
                                // surrogate pairs reassemble naturally.
                                out.append(code.toChar())
                                pos += 6
                            }
                            else -> fail()
                        }
                    }
                    ch < ' ' -> fail() // raw control chars are invalid JSON
                    else -> {
                        out.append(ch)
                        pos++
                    }
                }
            }
            fail()
        }

        private fun parseLiteral(word: String, value: Any?): Any? {
            if (!text.startsWith(word, pos)) fail()
            pos += word.length
            return value
        }

        private fun parseNumber(): Double {
            val start = pos
            if (pos < text.length && text[pos] == '-') pos++
            while (pos < text.length && text[pos].isDigit()) pos++
            if (pos < text.length && text[pos] == '.') {
                pos++
                while (pos < text.length && text[pos].isDigit()) pos++
            }
            if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
                pos++
                if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
                while (pos < text.length && text[pos].isDigit()) pos++
            }
            if (pos == start) fail()
            return text.substring(start, pos).toDoubleOrNull() ?: fail()
        }
    }
}

/** SharedPreferences persistence for custom modes ("custom_modes"). */
class CustomModeStore(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("custom_modes", Context.MODE_PRIVATE)

    fun list(): List<CustomMode> = try {
        CustomModes.decode(prefs.getString(KEY_MODES, null))
    } catch (_: Throwable) {
        emptyList()
    }

    /** Insert [mode], or replace the existing mode with the same id. */
    fun save(mode: CustomMode) {
        try {
            val updated = list().filter { it.id != mode.id } + mode
            prefs.edit().putString(KEY_MODES, CustomModes.encode(updated)).apply()
        } catch (_: Throwable) {
            // Best-effort persistence; never crash the UI over a mode.
        }
    }

    fun delete(id: String) {
        try {
            val updated = list().filter { it.id != id }
            prefs.edit().putString(KEY_MODES, CustomModes.encode(updated)).apply()
        } catch (_: Throwable) {
            // See save().
        }
    }

    private companion object {
        const val KEY_MODES = "modes_json"
    }
}

/**
 * Snapshot [settings] plus the V3 extras (which are not fields of
 * [RecordingSettings] yet) into a named [CustomMode].
 * [watermarkPosition] is the WatermarkPosition enum name, stored as-is.
 */
fun customModeFrom(
    name: String,
    id: String,
    settings: RecordingSettings,
    touch: Boolean,
    watermarkEnabled: Boolean,
    watermarkText: String,
    watermarkPosition: String,
): CustomMode = CustomMode(
    id = id,
    name = name,
    audioSource = settings.audioSource.name,
    resolution = settings.resolution.name,
    fps = settings.fps,
    quality = settings.quality.name,
    countdownSec = settings.countdownSec,
    overlayEnabled = settings.overlayEnabled,
    facecamEnabled = settings.facecamEnabled,
    touchIndicatorEnabled = touch,
    watermarkEnabled = watermarkEnabled,
    watermarkText = watermarkText,
    watermarkPosition = watermarkPosition,
    micGain = settings.micGain,
    internalGain = settings.internalGain,
    captureScope = settings.captureScope.name,
    bubbleMode = settings.bubbleMode.name,
)

/**
 * Apply this mode onto [base], returning the updated settings. Only the
 * fields that exist on [RecordingSettings] today are applied; the
 * integrator applies [CustomMode.touchIndicatorEnabled] and the
 * watermark fields itself. Unknown enum names keep the [base] value,
 * and [RecordingSettings.mode] (the built-in preset) is left untouched.
 */
fun CustomMode.applyTo(base: RecordingSettings): RecordingSettings = base.copy(
    audioSource = AudioSource.entries.firstOrNull { it.name == audioSource } ?: base.audioSource,
    resolution = Resolution.entries.firstOrNull { it.name == resolution } ?: base.resolution,
    fps = fps.coerceIn(1, 240),
    quality = Quality.entries.firstOrNull { it.name == quality } ?: base.quality,
    countdownSec = countdownSec.coerceIn(0, 60),
    overlayEnabled = overlayEnabled,
    facecamEnabled = facecamEnabled,
    micGain = if (micGain.isFinite()) micGain.coerceIn(0f, 10f) else base.micGain,
    internalGain = if (internalGain.isFinite()) internalGain.coerceIn(0f, 10f) else base.internalGain,
    captureScope = CaptureScope.entries.firstOrNull { it.name == captureScope }
        ?: base.captureScope,
    bubbleMode = BubbleMode.entries.firstOrNull { it.name == bubbleMode }
        ?: base.bubbleMode,
)
