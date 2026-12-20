package com.bisto.screenrecorder.editor

import kotlin.math.abs

/**
 * Recorder 1.5.0 editor-efficiency model: the whole non-destructive edit
 * session for one recording, as pure immutable data (no Android types), so
 * undo/redo, ripple-delete segment maths, export-preset planning, the
 * source->output time map and draft JSON are all JVM unit-testable
 * (see EditorEfficiencyTest).
 *
 * Nothing here touches the original recording. A session only *describes*
 * an export: trim window, split points, ripple-deleted ranges, burned-in
 * text overlays, caption burn-in style, a GL filter preset, an optional
 * music/voiceover track and the chosen export preset. [EditOps] are the
 * only ways the UI mutates it, each returning a new session that the
 * [UndoStack] can step back/forward through. [EditSessionCodec] is the
 * draft-autosave format (hand-rolled JSON: org.json is stubbed in unit
 * tests and no JSON library is on the classpath).
 */

/** GL colour filter presets; params feed the transcode fragment shader. */
enum class FilterPreset(
    val label: String,
    val brightness: Float,
    val contrast: Float,
    val saturation: Float,
    /** -1 (cool/blue) .. +1 (warm/orange); 0 = neutral. */
    val temperature: Float,
    /** 0 = colour, 1 = full black & white. */
    val grayscale: Float,
) {
    NONE("None", 0f, 1f, 1f, 0f, 0f),
    BRIGHT("Bright", 0.12f, 0.96f, 1.05f, 0f, 0f),
    CONTRAST("Contrast", -0.02f, 1.28f, 1.05f, 0f, 0f),
    VIVID("Vivid", 0.02f, 1.10f, 1.40f, 0f, 0f),
    WARM("Warm", 0.03f, 1.05f, 1.12f, 0.35f, 0f),
    COOL("Cool", 0f, 1.05f, 1.08f, -0.35f, 0f),
    MONO("B&W", 0f, 1.08f, 1f, 0f, 1f),
}

/** Caption burn-in text size, as a fraction of the output height. */
enum class CaptionSize(val label: String, val heightFraction: Float) {
    SMALL("S", 0.032f),
    MEDIUM("M", 0.045f),
    LARGE("L", 0.062f),
}

/**
 * How transcript captions are burned into an export. Colours are ARGB
 * ints (same bit layout as android.graphics.Color) so the pure model does
 * not need Android types. [backgroundArgb] alpha 0 = no backdrop box.
 */
data class CaptionStyle(
    val enabled: Boolean = false,
    val size: CaptionSize = CaptionSize.MEDIUM,
    val textColorArgb: Int = 0xFFFFFFFF.toInt(),
    val backgroundArgb: Int = 0xB3000000.toInt(),
    /** true = bottom of frame (usual), false = top. */
    val atBottom: Boolean = true,
) {
    companion object {
        /** Colour choices offered in the UI (label to ARGB). */
        val TEXT_COLORS: List<Pair<String, Int>> = listOf(
            "White" to 0xFFFFFFFF.toInt(),
            "Yellow" to 0xFFFFEB3B.toInt(),
            "Cyan" to 0xFF22D3EE.toInt(),
            "Black" to 0xFF000000.toInt(),
        )
        val BACKGROUND_COLORS: List<Pair<String, Int>> = listOf(
            "Dark" to 0xB3000000.toInt(),
            "Blue" to 0xB30B2340.toInt(),
            "None" to 0x00000000,
            "Light" to 0xB3FFFFFF.toInt(),
        )
    }
}

/**
 * One burned-in text overlay. [xNorm]/[yNorm] are the text *centre* in
 * normalized display coordinates (0..1); it is shown for source times in
 * [[startMs], [endMs]) (endMs <= startMs means "until the end").
 */
data class TextOverlay(
    val id: Long,
    val text: String,
    val xNorm: Float = 0.5f,
    val yNorm: Float = 0.15f,
    val startMs: Long = 0,
    val endMs: Long = 0,
    /** Font size as a fraction of the output height. */
    val sizeFraction: Float = 0.05f,
    val colorArgb: Int = 0xFFFFFFFF.toInt(),
    val backgroundArgb: Int = 0x66000000,
) {
    fun isActiveAt(sourceMs: Long): Boolean =
        sourceMs >= startMs && (endMs <= startMs || sourceMs < endMs)

    /** Clamp every field into a renderable range; blank text stays blank. */
    fun sanitized(): TextOverlay = copy(
        xNorm = if (xNorm.isFinite()) xNorm.coerceIn(0f, 1f) else 0.5f,
        yNorm = if (yNorm.isFinite()) yNorm.coerceIn(0f, 1f) else 0.15f,
        startMs = startMs.coerceAtLeast(0),
        endMs = endMs.coerceAtLeast(0),
        sizeFraction = if (sizeFraction.isFinite()) {
            sizeFraction.coerceIn(0.015f, 0.20f)
        } else 0.05f,
    )
}

/** A ripple-deleted source range [startMs, endMs): removed, rest joins up. */
data class DeletedRange(val startMs: Long, val endMs: Long)

/** One timeline segment between split points (or the trim edges). */
data class EditSegment(
    val startMs: Long,
    val endMs: Long,
    val deleted: Boolean,
    /** Some (not all) of the segment is ripple-deleted. */
    val partiallyDeleted: Boolean = false,
) {
    val lengthMs: Long get() = endMs - startMs
    fun contains(ms: Long): Boolean = ms in startMs until endMs
}

/**
 * The full edit session. [trimEndMs] <= 0 means "to the end of the
 * recording" (so a draft saved before the duration was probed still
 * means full length). Split points and deleted ranges are source times.
 */
data class EditSession(
    val trimStartMs: Long = 0,
    val trimEndMs: Long = 0,
    val splitPointsMs: List<Long> = emptyList(),
    val deletedRanges: List<DeletedRange> = emptyList(),
    val texts: List<TextOverlay> = emptyList(),
    val filter: FilterPreset = FilterPreset.NONE,
    val caption: CaptionStyle = CaptionStyle(),
    /** SAF content URI string for the music/voiceover track, if picked. */
    val musicUri: String? = null,
    val musicName: String = "",
    /** Linear gains 0..1.5 applied when mixing on export. */
    val musicVolume: Float = 0.5f,
    val originalVolume: Float = 1f,
    val preset: ExportPreset = ExportPreset.ORIGINAL,
) {
    /** Effective trim window clamped into [0, durationMs]. */
    fun trimWindow(durationMs: Long): LongRange {
        if (durationMs <= 0) return 0L..0L
        val start = trimStartMs.coerceIn(0, durationMs)
        val end = if (trimEndMs <= 0) durationMs
            else trimEndMs.coerceIn(0, durationMs)
        return if (end > start) start..end else start..start
    }

    /**
     * Timeline segments inside the trim window, cut at every split point.
     * A segment counts as ripple-deleted only when deleted ranges cover
     * it *entirely*. (Centre-based marking was wrong after removing a
     * split next to a deleted segment: the merged segment could be
     * marked deleted or kept wholesale depending on where its centre
     * landed. A partially deleted merged segment now shows as kept,
     * and [keepRanges] still cuts the deleted part out exactly.)
     */
    fun segments(durationMs: Long): List<EditSegment> {
        val window = trimWindow(durationMs)
        if (window.last <= window.first) return emptyList()
        val cuts = (listOf(window.first) +
            splitPointsMs.filter { it > window.first && it < window.last } +
            listOf(window.last)).distinct().sorted()
        return cuts.zipWithNext { start, end ->
            val fully = isFullyDeleted(start, end)
            EditSegment(
                startMs = start,
                endMs = end,
                deleted = fully,
                partiallyDeleted = !fully && deletedRanges.any {
                    it.startMs < end && it.endMs > start
                },
            )
        }.filter { it.lengthMs > 0 }
    }

    /** True when [startMs, endMs) is covered by the deleted ranges. */
    fun isFullyDeleted(startMs: Long, endMs: Long): Boolean {
        if (endMs <= startMs) return false
        var coveredTo = startMs
        for (range in deletedRanges.sortedBy { it.startMs }) {
            if (range.startMs > coveredTo) break
            if (range.endMs > coveredTo) coveredTo = range.endMs
            if (coveredTo >= endMs) return true
        }
        return coveredTo >= endMs
    }

    /**
     * Source ranges that survive into the export: the trim window with
     * every deleted range subtracted directly (not via segment
     * marking, so partial overlaps — e.g. after removing a split next
     * to a ripple-deleted segment — cut exactly the deleted part).
     * Adjacent ranges merged. Empty when everything is deleted —
     * callers must refuse to export then.
     */
    fun keepRanges(durationMs: Long): List<LongRange> {
        val window = trimWindow(durationMs)
        if (window.last <= window.first) return emptyList()
        var kept = listOf(window.first..window.last)
        for (deleted in deletedRanges) {
            val cutStart = deleted.startMs.coerceIn(window.first, window.last)
            val cutEnd = deleted.endMs.coerceIn(window.first, window.last)
            if (cutEnd <= cutStart) continue
            kept = kept.flatMap { range ->
                when {
                    cutEnd <= range.first || cutStart >= range.last ->
                        listOf(range)
                    else -> listOfNotNull(
                        (range.first..cutStart)
                            .takeIf { it.last > it.first },
                        (cutEnd..range.last)
                            .takeIf { it.last > it.first },
                    )
                }
            }
            if (kept.isEmpty()) break
        }
        val merged = mutableListOf<LongRange>()
        for (range in kept.sortedBy { it.first }) {
            val previous = merged.lastOrNull()
            if (previous != null && range.first <= previous.last) {
                merged[merged.lastIndex] =
                    previous.first..maxOf(previous.last, range.last)
            } else {
                merged += range
            }
        }
        return merged
    }

    /** True when the export must re-encode pixels (filter/text/captions). */
    val hasVisualEffects: Boolean
        get() = filter != FilterPreset.NONE || texts.isNotEmpty() ||
            caption.enabled

    /** True when anything differs from "export the whole recording". */
    fun hasEdits(durationMs: Long): Boolean {
        val window = trimWindow(durationMs)
        return hasVisualEffects || musicUri != null ||
            deletedRanges.isNotEmpty() || splitPointsMs.isNotEmpty() ||
            window.first > 0 || (durationMs > 0 && window.last < durationMs)
    }
}

/**
 * Pure edit operations. Every op validates and returns the *same* session
 * when the request is a no-op or invalid, so the undo stack never gains
 * empty steps.
 */
object EditOps {

    /** Smallest segment a split may create on either side. */
    const val MIN_SEGMENT_MS = 300L

    fun setTrim(session: EditSession, startMs: Long, endMs: Long,
                durationMs: Long): EditSession {
        if (durationMs <= 0) return session
        val start = startMs.coerceIn(0, durationMs)
        val end = endMs.coerceIn(0, durationMs)
        if (end - start < MIN_SEGMENT_MS) return session
        // Store "to the end" as 0 so the draft survives duration changes.
        val storedEnd = if (end >= durationMs) 0L else end
        if (session.trimStartMs == start && session.trimEndMs == storedEnd) {
            return session
        }
        return session.copy(trimStartMs = start, trimEndMs = storedEnd)
    }

    /**
     * Split at the playhead (one tap): adds a split point, unless it is
     * too close to the trim edges or an existing split to form a usable
     * segment.
     */
    fun addSplit(session: EditSession, atMs: Long,
                 durationMs: Long): EditSession {
        val window = session.trimWindow(durationMs)
        if (atMs - window.first < MIN_SEGMENT_MS ||
            window.last - atMs < MIN_SEGMENT_MS
        ) return session
        if (session.splitPointsMs.any { abs(it - atMs) < MIN_SEGMENT_MS }) {
            return session
        }
        return session.copy(
            splitPointsMs = (session.splitPointsMs + atMs).sorted())
    }

    fun removeSplit(session: EditSession, atMs: Long): EditSession {
        if (atMs !in session.splitPointsMs) return session
        return session.copy(
            splitPointsMs = session.splitPointsMs - atMs)
    }

    /**
     * Ripple-delete the segment under [atMs]: the segment is marked
     * deleted and the surviving ranges join back-to-back on export.
     * Refuses to delete the last surviving segment.
     */
    fun rippleDeleteSegmentAt(session: EditSession, atMs: Long,
                              durationMs: Long): EditSession {
        val segments = session.segments(durationMs)
        val target = segments.firstOrNull { it.contains(atMs) }
            ?: segments.lastOrNull()?.takeIf { atMs >= it.endMs }
            ?: return session
        if (target.deleted) return session
        // Refuse when deleting this segment would leave nothing kept
        // (partial deletions from removed splits make a plain segment
        // count unreliable).
        val after = session.copy(
            deletedRanges = session.deletedRanges +
                DeletedRange(target.startMs, target.endMs))
        if (after.keepRanges(durationMs).isEmpty()) return session
        return after
    }

    /**
     * Undo ripple deletion over the segment under [atMs]: subtracts the
     * segment's range from the deleted ranges (splitting a deleted
     * range that extends beyond it), so restoring also works for a
     * partially deleted merged segment after a split was removed.
     */
    fun restoreSegmentAt(session: EditSession, atMs: Long,
                         durationMs: Long): EditSession {
        val segments = session.segments(durationMs)
        val target = segments.firstOrNull { it.contains(atMs) }
            ?: segments.lastOrNull()?.takeIf { atMs >= it.endMs }
            ?: return session
        val remaining = session.deletedRanges.flatMap { range ->
            when {
                range.endMs <= target.startMs ||
                    range.startMs >= target.endMs -> listOf(range)
                else -> listOfNotNull(
                    DeletedRange(range.startMs, target.startMs)
                        .takeIf { it.endMs > it.startMs },
                    DeletedRange(target.endMs, range.endMs)
                        .takeIf { it.endMs > it.startMs },
                )
            }
        }
        if (remaining == session.deletedRanges) return session
        return session.copy(deletedRanges = remaining)
    }

    fun addText(session: EditSession, overlay: TextOverlay): EditSession {
        val clean = overlay.sanitized()
        if (clean.text.isBlank()) return session
        return session.copy(texts = session.texts + clean)
    }

    fun updateText(session: EditSession, overlay: TextOverlay): EditSession {
        if (session.texts.none { it.id == overlay.id }) return session
        val clean = overlay.sanitized()
        return session.copy(texts = session.texts.map {
            if (it.id == overlay.id) clean else it
        }.filter { it.text.isNotBlank() })
    }

    fun removeText(session: EditSession, id: Long): EditSession {
        if (session.texts.none { it.id == id }) return session
        return session.copy(texts = session.texts.filter { it.id != id })
    }

    fun setFilter(session: EditSession, filter: FilterPreset): EditSession =
        if (session.filter == filter) session else session.copy(filter = filter)

    fun setCaption(session: EditSession, caption: CaptionStyle): EditSession =
        if (session.caption == caption) session
        else session.copy(caption = caption)

    fun setMusic(session: EditSession, uri: String?, name: String): EditSession =
        session.copy(musicUri = uri?.takeIf { it.isNotBlank() },
            musicName = if (uri.isNullOrBlank()) "" else name)

    fun setVolumes(session: EditSession, musicVolume: Float,
                   originalVolume: Float): EditSession = session.copy(
        musicVolume = sanitizeGain(musicVolume, 0.5f),
        originalVolume = sanitizeGain(originalVolume, 1f),
    )

    fun setPreset(session: EditSession, preset: ExportPreset): EditSession =
        if (session.preset == preset) session
        else session.copy(preset = preset)

    private fun sanitizeGain(value: Float, fallback: Float): Float =
        if (value.isFinite()) value.coerceIn(0f, 1.5f) else fallback
}

/**
 * Bounded undo/redo stack over immutable session snapshots. Pushing a
 * value equal to the current one is ignored; a fresh push clears redo.
 */
class UndoStack<T>(initial: T, private val capacity: Int = 60) {
    var current: T = initial
        private set
    private val undoStack = ArrayDeque<T>()
    private val redoStack = ArrayDeque<T>()

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()
    val undoDepth: Int get() = undoStack.size

    fun push(next: T): T {
        if (next == current) return current
        undoStack.addLast(current)
        while (undoStack.size > capacity.coerceAtLeast(1)) {
            undoStack.removeFirst()
        }
        redoStack.clear()
        current = next
        return current
    }

    fun undo(): T {
        if (undoStack.isEmpty()) return current
        redoStack.addLast(current)
        current = undoStack.removeLast()
        return current
    }

    fun redo(): T {
        if (redoStack.isEmpty()) return current
        undoStack.addLast(current)
        current = redoStack.removeLast()
        return current
    }

    /** Replace everything (e.g. a restored draft) with no history. */
    fun reset(value: T): T {
        undoStack.clear()
        redoStack.clear()
        current = value
        return current
    }
}

/**
 * One-tap export presets. [maxLongEdge] 0 = no downscale (never
 * upscales); [bitrateCapBps] 0 = no cap beyond the pipeline estimate;
 * [fpsCap] 0 = keep source frame rate. WhatsApp favours a small file
 * (720p-class, ~2.5 Mb/s); Shorts/TikTok are vertical 9:16 up to
 * 1080x1920; Original keeps geometry and only re-encodes when effects
 * or a music track force it (see [ExportPresets.plan]).
 */
enum class ExportPreset(
    val label: String,
    val suffix: String,
    val aspect: CropAspect,
    val maxLongEdge: Int,
    val bitrateCapBps: Int,
    val fpsCap: Int,
    val description: String,
) {
    WHATSAPP("WhatsApp", "whatsapp", CropAspect.ORIGINAL, 1280,
        2_500_000, 30, "720p-class, small file for sharing"),
    SHORTS("Shorts", "shorts", CropAspect.VERTICAL_9_16, 1920,
        16_000_000, 60, "Vertical 9:16 up to 1080×1920"),
    TIKTOK("TikTok", "tiktok", CropAspect.VERTICAL_9_16, 1920,
        10_000_000, 60, "Vertical 9:16 up to 1080×1920"),
    ORIGINAL("Original", "edited", CropAspect.ORIGINAL, 0,
        0, 0, "Full size; lossless when no effects"),
}

/** A resolved export: geometry + whether pixels must be re-encoded. */
data class PresetPlan(
    val preset: ExportPreset,
    val aspect: CropAspect,
    val maxLongEdge: Int,
    val bitrateCapBps: Int,
    val fpsCap: Int,
    val needsReencode: Boolean,
    val outputName: String,
)

object ExportPresets {

    /**
     * Resolve [preset] against the session. Re-encoding is required for
     * every preset except Original-with-only-trim/ripple/splits, which
     * can be a lossless sample copy (fast, identical quality). A music
     * track always forces the transcode+mix path.
     */
    fun plan(
        preset: ExportPreset,
        displayName: String?,
        session: EditSession,
    ): PresetPlan {
        val needsReencode = preset != ExportPreset.ORIGINAL ||
            session.hasVisualEffects || session.musicUri != null
        return PresetPlan(
            preset = preset,
            aspect = preset.aspect,
            maxLongEdge = preset.maxLongEdge,
            bitrateCapBps = preset.bitrateCapBps,
            fpsCap = preset.fpsCap,
            needsReencode = needsReencode,
            outputName = "${VideoEditor.baseName(displayName)}" +
                "_${preset.suffix}.mp4",
        )
    }
}

/**
 * Maps source timestamps onto the exported timeline when keep-ranges are
 * concatenated (ripple delete / trim). Pure; used by the transcode
 * pipeline for frame/audio PTS and by tests.
 */
class TimeMap(keepRanges: List<LongRange>) {
    /** Normalized (sorted, merged, non-empty) keep ranges, ms. */
    val ranges: List<LongRange> = normalize(keepRanges)

    val totalOutputMs: Long =
        ranges.sumOf { (it.last - it.first).coerceAtLeast(0) }

    /** Output ms for a source ms, or null when it was ripple-deleted. */
    fun mapMs(sourceMs: Long): Long? {
        var offset = 0L
        for (range in ranges) {
            if (sourceMs < range.first) return null
            if (sourceMs <= range.last) {
                return offset + (sourceMs - range.first)
            }
            offset += range.last - range.first
        }
        return null
    }

    /** True when [sourceMs] survives into the export. */
    fun isKept(sourceMs: Long): Boolean = mapMs(sourceMs) != null

    companion object {
        fun normalize(ranges: List<LongRange>): List<LongRange> {
            val sorted = ranges.filter { it.last > it.first }
                .sortedBy { it.first }
            val merged = mutableListOf<LongRange>()
            for (range in sorted) {
                val previous = merged.lastOrNull()
                if (previous != null && range.first <= previous.last) {
                    merged[merged.lastIndex] =
                        previous.first..maxOf(previous.last, range.last)
                } else {
                    merged += range
                }
            }
            return merged
        }
    }
}

/**
 * Draft JSON for [EditSession]: encode + a tolerant decode (unknown or
 * missing fields fall back to defaults, malformed JSON yields null so a
 * corrupt draft never blocks the editor). Includes a tiny JSON parser —
 * enough for objects/arrays/strings/numbers/booleans/null.
 */
object EditSessionCodec {

    const val VERSION = 1

    fun encode(session: EditSession): String {
        val out = StringBuilder()
        out.append("{\"v\":").append(VERSION)
        out.append(",\"trimStartMs\":").append(session.trimStartMs)
        out.append(",\"trimEndMs\":").append(session.trimEndMs)
        out.append(",\"splits\":[")
            .append(session.splitPointsMs.joinToString(",")).append(']')
        out.append(",\"deleted\":[")
        out.append(session.deletedRanges.joinToString(",") {
            "[${it.startMs},${it.endMs}]"
        }).append(']')
        out.append(",\"texts\":[")
        out.append(session.texts.joinToString(",") { text ->
            buildString {
                append("{\"id\":").append(text.id)
                append(",\"text\":").append(quote(text.text))
                append(",\"x\":").append(text.xNorm)
                append(",\"y\":").append(text.yNorm)
                append(",\"startMs\":").append(text.startMs)
                append(",\"endMs\":").append(text.endMs)
                append(",\"size\":").append(text.sizeFraction)
                append(",\"color\":").append(text.colorArgb)
                append(",\"bg\":").append(text.backgroundArgb)
                append('}')
            }
        }).append(']')
        out.append(",\"filter\":").append(quote(session.filter.name))
        out.append(",\"caption\":{")
        out.append("\"enabled\":").append(session.caption.enabled)
        out.append(",\"size\":").append(quote(session.caption.size.name))
        out.append(",\"color\":").append(session.caption.textColorArgb)
        out.append(",\"bg\":").append(session.caption.backgroundArgb)
        out.append(",\"bottom\":").append(session.caption.atBottom)
        out.append('}')
        out.append(",\"musicUri\":")
            .append(session.musicUri?.let { quote(it) } ?: "null")
        out.append(",\"musicName\":").append(quote(session.musicName))
        out.append(",\"musicVolume\":").append(session.musicVolume)
        out.append(",\"originalVolume\":").append(session.originalVolume)
        out.append(",\"preset\":").append(quote(session.preset.name))
        out.append('}')
        return out.toString()
    }

    fun decode(json: String): EditSession? {
        val root = try {
            JsonParser(json).parse() as? Map<*, *> ?: return null
        } catch (_: Throwable) {
            return null
        }
        fun long(key: String, fallback: Long = 0): Long =
            (root[key] as? Number)?.toLong() ?: fallback
        fun float(key: String, fallback: Float): Float =
            (root[key] as? Number)?.toFloat()?.takeIf { it.isFinite() }
                ?: fallback
        fun string(key: String): String? = root[key] as? String

        val splits = (root["splits"] as? List<*>)?.mapNotNull {
            (it as? Number)?.toLong()
        }?.sorted() ?: emptyList()
        val deleted = (root["deleted"] as? List<*>)?.mapNotNull { entry ->
            val pair = entry as? List<*> ?: return@mapNotNull null
            val start = (pair.getOrNull(0) as? Number)?.toLong()
            val end = (pair.getOrNull(1) as? Number)?.toLong()
            if (start != null && end != null && end > start) {
                DeletedRange(start.coerceAtLeast(0), end)
            } else null
        } ?: emptyList()
        val texts = (root["texts"] as? List<*>)?.mapNotNull { entry ->
            val map = entry as? Map<*, *> ?: return@mapNotNull null
            val text = map["text"] as? String ?: return@mapNotNull null
            if (text.isBlank()) return@mapNotNull null
            TextOverlay(
                id = (map["id"] as? Number)?.toLong() ?: 0L,
                text = text,
                xNorm = (map["x"] as? Number)?.toFloat() ?: 0.5f,
                yNorm = (map["y"] as? Number)?.toFloat() ?: 0.15f,
                startMs = (map["startMs"] as? Number)?.toLong() ?: 0L,
                endMs = (map["endMs"] as? Number)?.toLong() ?: 0L,
                sizeFraction = (map["size"] as? Number)?.toFloat() ?: 0.05f,
                colorArgb = (map["color"] as? Number)?.toInt()
                    ?: 0xFFFFFFFF.toInt(),
                backgroundArgb = (map["bg"] as? Number)?.toInt()
                    ?: 0x66000000,
            ).sanitized()
        } ?: emptyList()
        val captionMap = root["caption"] as? Map<*, *>
        val caption = CaptionStyle(
            enabled = captionMap?.get("enabled") as? Boolean ?: false,
            size = enumOrNull<CaptionSize>(captionMap?.get("size") as? String)
                ?: CaptionSize.MEDIUM,
            textColorArgb = (captionMap?.get("color") as? Number)?.toInt()
                ?: 0xFFFFFFFF.toInt(),
            backgroundArgb = (captionMap?.get("bg") as? Number)?.toInt()
                ?: 0xB3000000.toInt(),
            atBottom = captionMap?.get("bottom") as? Boolean ?: true,
        )
        return EditSession(
            trimStartMs = long("trimStartMs").coerceAtLeast(0),
            trimEndMs = long("trimEndMs").coerceAtLeast(0),
            splitPointsMs = splits,
            deletedRanges = deleted,
            texts = texts,
            filter = enumOrNull<FilterPreset>(string("filter"))
                ?: FilterPreset.NONE,
            caption = caption,
            musicUri = string("musicUri")?.takeIf { it.isNotBlank() },
            musicName = string("musicName") ?: "",
            musicVolume = float("musicVolume", 0.5f).coerceIn(0f, 1.5f),
            originalVolume = float("originalVolume", 1f).coerceIn(0f, 1.5f),
            preset = enumOrNull<ExportPreset>(string("preset"))
                ?: ExportPreset.ORIGINAL,
        )
    }

    private inline fun <reified T : Enum<T>> enumOrNull(name: String?): T? =
        name?.let { wanted -> enumValues<T>().firstOrNull { it.name == wanted } }

    private fun quote(value: String): String = buildString {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append("\\u%04x".format(ch.code))
                } else append(ch)
            }
        }
        append('"')
    }

    /** Minimal recursive-descent JSON parser (values only). */
    private class JsonParser(private val text: String) {
        private var pos = 0

        fun parse(): Any? {
            val value = value()
            skipWhitespace()
            if (pos != text.length) error("trailing characters")
            return value
        }

        private fun skipWhitespace() {
            while (pos < text.length && text[pos].isWhitespace()) pos++
        }

        private fun value(): Any? {
            skipWhitespace()
            if (pos >= text.length) error("unexpected end")
            return when (text[pos]) {
                '{' -> obj()
                '[' -> array()
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> number()
            }
        }

        private fun literal(word: String, result: Any?): Any? {
            if (!text.startsWith(word, pos)) error("bad literal")
            pos += word.length
            return result
        }

        private fun obj(): Map<String, Any?> {
            val map = LinkedHashMap<String, Any?>()
            pos++ // {
            skipWhitespace()
            if (pos < text.length && text[pos] == '}') {
                pos++; return map
            }
            while (true) {
                skipWhitespace()
                val key = string()
                skipWhitespace()
                if (pos >= text.length || text[pos] != ':') error("expected :")
                pos++
                map[key] = value()
                skipWhitespace()
                if (pos >= text.length) error("unterminated object")
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> { pos++; return map }
                    else -> error("expected , or }")
                }
            }
        }

        private fun array(): List<Any?> {
            val list = mutableListOf<Any?>()
            pos++ // [
            skipWhitespace()
            if (pos < text.length && text[pos] == ']') {
                pos++; return list
            }
            while (true) {
                list += value()
                skipWhitespace()
                if (pos >= text.length) error("unterminated array")
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> { pos++; return list }
                    else -> error("expected , or ]")
                }
            }
        }

        private fun string(): String {
            if (pos >= text.length || text[pos] != '"') error("expected string")
            pos++
            val out = StringBuilder()
            while (pos < text.length) {
                val ch = text[pos++]
                when (ch) {
                    '"' -> return out.toString()
                    '\\' -> {
                        if (pos >= text.length) error("bad escape")
                        when (val esc = text[pos++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (pos + 4 > text.length) error("bad \\u")
                                out.append(
                                    text.substring(pos, pos + 4)
                                        .toInt(16).toChar())
                                pos += 4
                            }
                            else -> error("bad escape $esc")
                        }
                    }
                    else -> out.append(ch)
                }
            }
            error("unterminated string")
        }

        private fun number(): Double {
            val start = pos
            while (pos < text.length &&
                text[pos] in "-+0123456789.eE") pos++
            if (start == pos) error("bad value")
            return text.substring(start, pos).toDouble()
        }
    }
}
