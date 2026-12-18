package com.bisto.screenrecorder.core

import kotlin.math.max
import kotlin.math.sqrt

/**
 * Pure-Kotlin transcript / "smart" metadata model and heuristics (V4).
 *
 * No Android imports on purpose: everything in this file runs in plain JVM
 * unit tests. Persistence lives in [SmartStore]; the JSON here is encoded and
 * decoded by hand (no org.json) for the same reason [BookmarkStore] does it.
 *
 * Time ranges ([ChapterHeuristic.silenceRanges] / [ChapterHeuristic.keepRanges])
 * are `startMs..endMs` timestamp boundaries: `last` is the end boundary of the
 * range, so a keep range `0..2300` and a remove range `2300..9700` share only
 * the boundary instant and a range's length is `last - first`.
 */

/** One recognised speech segment. [endMs] is the end boundary (>= [startMs]). */
data class TranscriptSegment(val startMs: Long, val endMs: Long, val text: String)

/** A chapter marker. [kind] is one of "silence", "highlight", "topic", "manual". */
data class Chapter(val atMs: Long, val title: String, val kind: String)

/** One loudness sample of a recording; [rms] is normalised roughly to 0f..1f. */
data class EnergySample(val atMs: Long, val rms: Float)

/** Sidecar metadata stored next to a recording (see [SmartStore]). */
data class SmartMeta(
    val tags: List<String> = emptyList(),
    val chapters: List<Chapter> = emptyList(),
    val energy: List<EnergySample> = emptyList(),
) {
    val isEmpty: Boolean get() = tags.isEmpty() && chapters.isEmpty() && energy.isEmpty()
}

/** JSON / SRT / plain-text (de)serialisation for transcript segments. */
object TranscriptCodec {

    /** `[{"startMs":0,"endMs":1200,"text":"..."}, ...]`, sorted by start. */
    fun encodeSegments(segments: List<TranscriptSegment>): String =
        segments.sortedBy { it.startMs }.joinToString(
            separator = ",", prefix = "[", postfix = "]"
        ) { segment ->
            val start = segment.startMs.coerceAtLeast(0)
            val end = segment.endMs.coerceAtLeast(start)
            "{\"startMs\":$start,\"endMs\":$end,\"text\":\"${escapeJson(segment.text)}\"}"
        }

    /**
     * Tolerant inverse of [encodeSegments]: malformed entries are skipped,
     * unknown fields ignored, a missing `text` becomes "", negative starts are
     * clamped to 0 and `endMs < startMs` is raised to `startMs`. Sorted by
     * start. Never throws.
     */
    fun decodeSegments(json: String): List<TranscriptSegment> {
        val result = mutableListOf<TranscriptSegment>()
        for (obj in JsonMini.objectsIn(json)) {
            val fields = JsonMini.fields(obj)
            val start = JsonMini.longField(fields, "startMs") ?: continue
            val end = JsonMini.longField(fields, "endMs") ?: continue
            val clampedStart = start.coerceAtLeast(0)
            result += TranscriptSegment(
                startMs = clampedStart,
                endMs = end.coerceAtLeast(clampedStart),
                text = JsonMini.stringField(fields, "text") ?: "",
            )
        }
        return result.sortedBy { it.startMs }
    }

    /**
     * SubRip subtitles: numbered blocks, `HH:MM:SS,mmm --> HH:MM:SS,mmm`.
     * Sorted by start, blank-text segments skipped, and `end > start` is
     * enforced (a degenerate end becomes `start + 1` ms).
     */
    fun toSrt(segments: List<TranscriptSegment>): String {
        val usable = segments.filter { it.text.isNotBlank() }.sortedBy { it.startMs }
        if (usable.isEmpty()) return ""
        return usable.mapIndexed { index, segment ->
            val start = segment.startMs.coerceAtLeast(0)
            val end = max(segment.endMs, start + 1)
            "${index + 1}\n${srtTimestamp(start)} --> ${srtTimestamp(end)}\n${segment.text.trim()}"
        }.joinToString(separator = "\n\n", postfix = "\n")
    }

    /**
     * Tolerant SRT parser: index lines optional, `.` or `,` before the
     * milliseconds, `MM:SS,mmm` accepted, malformed blocks skipped, multi-line
     * cue text kept joined with "\n". Sorted by start. Never throws.
     */
    fun parseSrt(srt: String): List<TranscriptSegment> {
        val result = mutableListOf<TranscriptSegment>()
        val blocks = srt.replace("\r\n", "\n").replace('\r', '\n')
            .split(Regex("\n[ \t]*\n"))
        for (block in blocks) {
            val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val timingIndex = lines.indexOfFirst { it.contains("-->") }
            if (timingIndex < 0) continue
            val parts = lines[timingIndex].split("-->")
            if (parts.size != 2) continue
            val start = parseSrtTimestamp(parts[0]) ?: continue
            val end = parseSrtTimestamp(parts[1]) ?: continue
            val text = lines.drop(timingIndex + 1).joinToString("\n").trim()
            if (text.isEmpty()) continue
            result += TranscriptSegment(start, max(end, start), text)
        }
        return result.sortedBy { it.startMs }
    }

    /** One `[mm:ss] text` line per non-blank segment (minutes may exceed 59). */
    fun toPlainText(segments: List<TranscriptSegment>): String =
        segments.filter { it.text.isNotBlank() }.sortedBy { it.startMs }
            .joinToString("\n") { segment ->
                val totalSeconds = segment.startMs.coerceAtLeast(0) / 1000
                val mm = (totalSeconds / 60).toString().padStart(2, '0')
                val ss = (totalSeconds % 60).toString().padStart(2, '0')
                "[$mm:$ss] ${segment.text.trim().replace(Regex("\\s*\n\\s*"), " ")}"
            }

    private fun srtTimestamp(ms: Long): String {
        val clamped = ms.coerceAtLeast(0)
        val hours = clamped / 3_600_000
        val minutes = (clamped / 60_000) % 60
        val seconds = (clamped / 1_000) % 60
        val millis = clamped % 1_000
        fun pad(value: Long, width: Int) = value.toString().padStart(width, '0')
        return "${pad(hours, 2)}:${pad(minutes, 2)}:${pad(seconds, 2)},${pad(millis, 3)}"
    }

    private fun parseSrtTimestamp(raw: String): Long? {
        // Take the first whitespace-delimited token (drops SRT cue settings).
        val token = raw.trim().split(Regex("\\s+")).firstOrNull() ?: return null
        val match = Regex("""(?:(\d+):)?(\d{1,2}):(\d{1,2})[,.](\d{1,3})""")
            .matchEntire(token) ?: return null
        val hours = match.groupValues[1].toLongOrNull() ?: 0
        val minutes = match.groupValues[2].toLongOrNull() ?: return null
        val seconds = match.groupValues[3].toLongOrNull() ?: return null
        val millis = match.groupValues[4].padEnd(3, '0').toLongOrNull() ?: return null
        return ((hours * 60 + minutes) * 60 + seconds) * 1_000 + millis
    }
}

/** Keyword / title / tag / search helpers over transcript text. */
object SmartText {

    /**
     * Term-frequency keywords of [text]: Unicode-letter tokens, lowercased,
     * at least 3 letters, English/Arabic/German stopwords removed. Arabic
     * words are kept as-is (no transliteration or letter normalisation).
     * Ranked by frequency, ties broken by first occurrence.
     */
    fun keywords(text: String, max: Int = 8): List<String> {
        if (max <= 0 || text.isBlank()) return emptyList()
        val counts = LinkedHashMap<String, Int>()
        val token = StringBuilder()
        fun flush() {
            if (token.length >= 3) {
                val word = token.toString().lowercase()
                if (word !in STOPWORDS) counts[word] = (counts[word] ?: 0) + 1
            }
            token.setLength(0)
        }
        for (ch in text) {
            if (ch.isLetter()) token.append(ch) else flush()
        }
        flush()
        // LinkedHashMap iteration is first-occurrence order; sortedByDescending
        // is stable, so equal frequencies keep that order.
        return counts.entries.sortedByDescending { it.value }.take(max).map { it.key }
    }

    /**
     * A suggested recording title: the top 4 keywords of the transcript,
     * title-cased and space-joined, or [fallbackDateLabel] when the
     * transcript yields no keywords.
     */
    fun suggestTitle(segments: List<TranscriptSegment>, fallbackDateLabel: String): String {
        val words = keywords(segments.joinToString(" ") { it.text }, max = 4)
        if (words.isEmpty()) return fallbackDateLabel.ifBlank { "Recording" }
        return words.joinToString(" ") { word ->
            word.replaceFirstChar { it.uppercaseChar() }
        }
    }

    /** Automatic tags for a transcript: its top [max] keywords. */
    fun autoTags(segments: List<TranscriptSegment>, max: Int = 5): List<String> =
        keywords(segments.joinToString(" ") { it.text }, max = max)

    /**
     * Segments whose text contains every word of [query] (case-insensitive
     * substring match), in chronological order. A blank query matches nothing.
     */
    fun searchSegments(
        segments: List<TranscriptSegment>,
        query: String,
    ): List<TranscriptSegment> {
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        return segments.sortedBy { it.startMs }.filter { segment ->
            val haystack = segment.text.lowercase()
            words.all { it in haystack }
        }
    }

    /** True when any segment matches [query] (see [searchSegments]). */
    fun transcriptContains(segments: List<TranscriptSegment>, query: String): Boolean =
        searchSegments(segments, query).isNotEmpty()

    private val STOPWORDS: Set<String> = setOf(
        // English
        "the", "and", "for", "that", "this", "with", "from", "have", "has", "had",
        "are", "was", "were", "will", "would", "can", "could", "should", "not",
        "but", "all", "any", "one", "two", "our", "you", "your", "they", "them",
        "their", "its", "into", "over", "under", "about", "after", "before",
        "when", "where", "which", "while", "what", "who", "how", "why", "there",
        "here", "then", "than", "too", "very", "just", "also", "more", "most",
        "other", "some", "such", "only", "own", "same", "out", "off", "again",
        "once", "because", "until", "per", "via", "get", "got", "let", "say",
        "says", "said", "see", "now", "way", "use", "used", "using", "like",
        // German
        "der", "die", "das", "und", "ist", "ein", "eine", "einer", "einem",
        "einen", "den", "dem", "des", "mit", "für", "von", "zum", "zur", "auf",
        "aus", "bei", "nach", "vor", "über", "unter", "auch", "aber", "oder",
        "wenn", "als", "wie", "noch", "nur", "schon", "sehr", "mehr", "ich",
        "mich", "mir", "dich", "dir", "sich", "wir", "ihr", "sie", "mein",
        "dein", "sein", "unser", "euer", "kein", "keine", "nicht", "doch",
        "dort", "hier", "was", "wer", "wann", "warum", "haben", "hat", "habe",
        "hast", "bin", "bist", "sind", "war", "waren", "wird", "werden", "kann",
        "können", "muss", "müssen", "soll", "sollen", "will", "wollen", "dann",
        "denn", "mal", "eben", "halt", "ja", "nein", "beim", "vom", "ans",
        "ins", "ums", "durch", "gegen", "ohne", "zwischen", "während", "wegen",
        // Arabic (kept in their written forms, incl. common hamza variants)
        "في", "من", "إلى", "الى", "على", "أن", "إن", "ان", "ما", "لا", "لم",
        "لن", "هو", "هي", "كان", "كانت", "يكون", "تكون", "هذا", "هذه", "ذلك",
        "تلك", "مع", "عن", "عند", "بعد", "قبل", "بين", "غير", "كل", "أي",
        "أيضا", "أيضاً", "ايضا", "ثم", "أو", "او", "لكن", "بل", "حتى", "إذا",
        "اذا", "لو", "لما", "كي", "لدى", "نحو", "دون", "خلال", "منذ", "حيث",
        "كما", "قد", "لقد", "يتم", "ذات", "نفس", "أكثر", "اكثر", "جدا", "جداً",
        "هناك", "هنا", "التي", "الذي", "الذين", "وهو", "وهي", "ولا", "وما",
        "فلا", "إلا", "الا", "أما", "اما", "عليه", "عليها", "فيه", "فيها",
        "منه", "منها", "به", "بها", "له", "لها", "لهم", "عندما", "بينما",
        "لأن", "لان", "حين", "لدى", "لدي", "أمام", "خلف", "تحت", "فوق",
    )
}

/** Chapter detection and silence-trim ranges from segments + energy samples. */
object ChapterHeuristic {

    private const val SILENCE_GAP_MS = 4_000L
    private const val HIGHLIGHT_MIN_GAP_MS = 20_000L
    private const val DEDUPE_WINDOW_MS = 5_000L
    private const val MAX_CHAPTERS = 50
    private const val INTRO_MIN_DURATION_MS = 60_000L
    private const val SILENCE_RMS = 0.02f
    private const val HIGHLIGHT_MIN_RMS = 0.35

    /**
     * Heuristic chapters for a recording:
     * - a silence gap of >= 4 s between segments starts a "silence" chapter at
     *   the next segment, titled from that segment's first words;
     * - loud energy moments (`rms > max(0.35, mean + 2sd)`) become "highlight"
     *   chapters, clustered at least 20 s apart (the peak of a cluster wins);
     * - with no segments, energy silence runs (`rms < 0.02` for >= 4 s) put a
     *   "silence" chapter where the silence ends;
     * - recordings longer than 60 s always start with an "Intro" chapter at 0.
     *
     * The merged list is sorted, deduplicated within 5 s (a titled chapter
     * beats a generic highlight at the same spot) and capped at 50.
     */
    fun chapters(
        segments: List<TranscriptSegment>,
        energy: List<EnergySample>,
        durationMs: Long,
    ): List<Chapter> {
        val duration = durationMs.coerceAtLeast(0)
        val found = mutableListOf<Chapter>()

        val sortedSegments = segments
            .filter { it.startMs in 0 until max(duration, 1) || duration == 0L }
            .sortedBy { it.startMs }
        if (sortedSegments.isNotEmpty()) {
            var previousEnd = sortedSegments.first().endMs
            for (segment in sortedSegments.drop(1)) {
                if (segment.startMs - previousEnd >= SILENCE_GAP_MS) {
                    found += Chapter(segment.startMs, titleFrom(segment.text), "silence")
                }
                previousEnd = max(previousEnd, segment.endMs)
            }
        } else {
            found += energySilenceChapters(energy, duration)
        }

        found += highlightChapters(energy)

        if (duration > INTRO_MIN_DURATION_MS) {
            found += Chapter(0, "Intro", "topic")
        }

        val sorted = found
            .filter { it.atMs in 0..duration }
            .sortedWith(compareBy<Chapter> { it.atMs }.thenBy { kindPriority(it.kind) })
        val deduped = mutableListOf<Chapter>()
        for (chapter in sorted) {
            val last = deduped.lastOrNull()
            if (last == null || chapter.atMs - last.atMs >= DEDUPE_WINDOW_MS) {
                deduped += chapter
            }
        }
        return deduped.take(MAX_CHAPTERS)
    }

    /**
     * Ranges to REMOVE for a silence trim: leading, trailing and inter-speech
     * silences of at least [minSilenceMs], keeping [padMs] of breathing room
     * around speech. Speech comes from [segments]; with no segments it is
     * derived from [energy] samples at or above the silence threshold.
     * Returns nothing when no speech is known at all (never trim everything).
     * Ranges are `startMs..endMs` boundaries (see file header).
     */
    fun silenceRanges(
        segments: List<TranscriptSegment>,
        energy: List<EnergySample>,
        durationMs: Long,
        minSilenceMs: Long = 2_500,
        padMs: Long = 300,
    ): List<LongRange> {
        val duration = durationMs.coerceAtLeast(0)
        if (duration == 0L) return emptyList()
        val minSilence = minSilenceMs.coerceAtLeast(0)
        val pad = padMs.coerceAtLeast(0)

        val speech = speechIntervals(segments, energy, duration)
        if (speech.isEmpty()) return emptyList()

        val remove = mutableListOf<LongRange>()
        fun addRemove(start: Long, end: Long) {
            if (end > start) remove += start.coerceIn(0, duration)..end.coerceIn(0, duration)
        }

        val first = speech.first()
        if (first.first >= minSilence) addRemove(0, first.first - pad)
        for (index in 1 until speech.size) {
            val gapStart = speech[index - 1].second
            val gapEnd = speech[index].first
            if (gapEnd - gapStart >= minSilence) addRemove(gapStart + pad, gapEnd - pad)
        }
        val last = speech.last()
        if (duration - last.second >= minSilence) addRemove(last.second + pad, duration)

        return remove.filter { it.last > it.first }
    }

    /**
     * Complement of [remove] within `0..durationMs`: the ranges to KEEP.
     * Overlapping/touching remove ranges are merged first; keep ranges
     * shorter than 500 ms are dropped.
     */
    fun keepRanges(durationMs: Long, remove: List<LongRange>): List<LongRange> {
        val duration = durationMs.coerceAtLeast(0)
        if (duration == 0L) return emptyList()
        val merged = mutableListOf<LongRange>()
        for (range in remove.sortedBy { it.first }) {
            val start = range.first.coerceIn(0, duration)
            val end = range.last.coerceIn(0, duration)
            if (end <= start) continue
            val last = merged.lastOrNull()
            if (last != null && start <= last.last) {
                if (end > last.last) merged[merged.lastIndex] = last.first..end
            } else {
                merged += start..end
            }
        }
        val keep = mutableListOf<LongRange>()
        var cursor = 0L
        for (range in merged) {
            if (range.first > cursor) keep += cursor..range.first
            cursor = max(cursor, range.last)
        }
        if (cursor < duration) keep += cursor..duration
        return keep.filter { it.last - it.first >= 500 }
    }

    // ---- Internals ----

    private fun kindPriority(kind: String): Int = when (kind) {
        "manual" -> 0
        "topic" -> 1
        "silence" -> 2
        else -> 3 // highlight
    }

    /** First up-to-5 words of [text], trimmed and capped, for a chapter title. */
    private fun titleFrom(text: String): String {
        val words = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return "New section"
        val title = words.take(5).joinToString(" ")
            .trimEnd('.', ',', ';', ':', '!', '?', '…')
            .take(48).trim()
        return title.ifBlank { "New section" }
    }

    private fun highlightChapters(energy: List<EnergySample>): List<Chapter> {
        val samples = energy.filter { it.rms.isFinite() }.sortedBy { it.atMs }
        if (samples.isEmpty()) return emptyList()
        val mean = samples.sumOf { it.rms.toDouble() } / samples.size
        val variance = samples.sumOf {
            val diff = it.rms.toDouble() - mean
            diff * diff
        } / samples.size
        val threshold = max(HIGHLIGHT_MIN_RMS, mean + 2 * sqrt(variance))
        val loud = samples.filter { it.rms.toDouble() > threshold }
        if (loud.isEmpty()) return emptyList()

        val chapters = mutableListOf<Chapter>()
        var index = 0
        while (index < loud.size) {
            // Peak of this cluster: loudest sample within the next 20 s.
            var peak = loud[index]
            var next = index + 1
            while (next < loud.size && loud[next].atMs - loud[index].atMs < HIGHLIGHT_MIN_GAP_MS) {
                if (loud[next].rms > peak.rms) peak = loud[next]
                next++
            }
            chapters += Chapter(peak.atMs, "Highlight", "highlight")
            // Skip everything closer than 20 s to the chosen peak.
            index = next
            while (index < loud.size && loud[index].atMs - peak.atMs < HIGHLIGHT_MIN_GAP_MS) {
                index++
            }
        }
        return chapters
    }

    /** Chapters where a >= 4 s run of near-silent energy ends (activity resumes). */
    private fun energySilenceChapters(energy: List<EnergySample>, duration: Long): List<Chapter> {
        val samples = energy.filter { it.rms.isFinite() }.sortedBy { it.atMs }
        if (samples.isEmpty()) return emptyList()
        val chapters = mutableListOf<Chapter>()
        var runStart: Long? = null
        for (sample in samples) {
            if (sample.rms < SILENCE_RMS) {
                if (runStart == null) runStart = sample.atMs
            } else {
                val start = runStart
                if (start != null && sample.atMs - start >= SILENCE_GAP_MS &&
                    sample.atMs in 1..duration
                ) {
                    chapters += Chapter(sample.atMs, "New section", "silence")
                }
                runStart = null
            }
        }
        // A trailing silence run has no following section, so no chapter.
        return chapters
    }

    /** Merged speech intervals `start to end`, clamped to `0..duration`. */
    private fun speechIntervals(
        segments: List<TranscriptSegment>,
        energy: List<EnergySample>,
        duration: Long,
    ): List<Pair<Long, Long>> {
        val raw: List<Pair<Long, Long>> = if (segments.isNotEmpty()) {
            segments.map {
                it.startMs.coerceIn(0, duration) to it.endMs.coerceIn(0, duration)
            }
        } else {
            val samples = energy.filter { it.rms.isFinite() }.sortedBy { it.atMs }
            samples.mapIndexedNotNull { index, sample ->
                if (sample.rms < SILENCE_RMS) return@mapIndexedNotNull null
                val nextAt = samples.getOrNull(index + 1)?.atMs
                val previousAt = samples.getOrNull(index - 1)?.atMs
                val end = nextAt ?: (sample.atMs + (previousAt?.let { sample.atMs - it } ?: 1_000))
                sample.atMs.coerceIn(0, duration) to end.coerceIn(0, duration)
            }
        }
        val merged = mutableListOf<Pair<Long, Long>>()
        for (interval in raw.filter { it.second > it.first }.sortedBy { it.first }) {
            val last = merged.lastOrNull()
            if (last != null && interval.first <= last.second) {
                if (interval.second > last.second) {
                    merged[merged.lastIndex] = last.first to interval.second
                }
            } else {
                merged += interval
            }
        }
        return merged
    }
}

/** Hand-rolled JSON for [SmartMeta] (tags + chapters + energy sidecar). */
object SmartMetaCodec {

    private val KINDS = setOf("silence", "highlight", "topic", "manual")

    fun encode(meta: SmartMeta): String {
        val tags = meta.tags.joinToString(separator = ",", prefix = "[", postfix = "]") {
            "\"${escapeJson(it)}\""
        }
        val chapters = meta.chapters.sortedBy { it.atMs }
            .joinToString(separator = ",", prefix = "[", postfix = "]") { chapter ->
                "{\"atMs\":${chapter.atMs.coerceAtLeast(0)}," +
                    "\"title\":\"${escapeJson(chapter.title)}\"," +
                    "\"kind\":\"${escapeJson(normalizeKind(chapter.kind))}\"}"
            }
        val energy = meta.energy.sortedBy { it.atMs }
            .joinToString(separator = ",", prefix = "[", postfix = "]") { sample ->
                val rms = if (sample.rms.isFinite()) sample.rms else 0f
                "{\"atMs\":${sample.atMs.coerceAtLeast(0)},\"rms\":$rms}"
            }
        return "{\"tags\":$tags,\"chapters\":$chapters,\"energy\":$energy}"
    }

    /**
     * Tolerant inverse of [encode]: missing/malformed parts become empty,
     * unknown chapter kinds become "topic", blank/duplicate tags are dropped.
     * Chapters and energy come back sorted by position. Never throws.
     */
    fun decode(json: String): SmartMeta {
        val outer = JsonMini.firstObject(json) ?: return SmartMeta()
        val fields = JsonMini.fields(outer)

        val tags = fields["tags"]?.let { JsonMini.stringArray(it) }.orEmpty()
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct()

        val chapters = fields["chapters"]?.let { JsonMini.objectsIn(it) }.orEmpty()
            .mapNotNull { obj ->
                val chapterFields = JsonMini.fields(obj)
                val atMs = JsonMini.longField(chapterFields, "atMs") ?: return@mapNotNull null
                Chapter(
                    atMs = atMs.coerceAtLeast(0),
                    title = JsonMini.stringField(chapterFields, "title") ?: "",
                    kind = normalizeKind(JsonMini.stringField(chapterFields, "kind") ?: ""),
                )
            }.sortedBy { it.atMs }

        val energy = fields["energy"]?.let { JsonMini.objectsIn(it) }.orEmpty()
            .mapNotNull { obj ->
                val sampleFields = JsonMini.fields(obj)
                val atMs = JsonMini.longField(sampleFields, "atMs") ?: return@mapNotNull null
                val rms = JsonMini.doubleField(sampleFields, "rms") ?: return@mapNotNull null
                EnergySample(atMs.coerceAtLeast(0), rms.toFloat())
            }.sortedBy { it.atMs }

        return SmartMeta(tags, chapters, energy)
    }

    private fun normalizeKind(kind: String): String =
        kind.trim().lowercase().takeIf { it in KINDS } ?: "topic"
}

/** JSON string escaping shared by the codecs above. */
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

/**
 * Minimal tolerant JSON reader: enough to pull fields out of the flat objects
 * and arrays the codecs write, while skipping anything malformed. String
 * contents are always scanned escape-aware, so a title containing `"kind":`
 * cannot confuse field lookup.
 */
private object JsonMini {

    /**
     * Top-level `{...}` objects in [text]. When [text] contains an array, only
     * the objects directly inside the first array are returned; otherwise the
     * objects in the whole text are (so a bare object parses too).
     */
    fun objectsIn(text: String): List<String> {
        val arrayStart = text.indexOf('[')
        val scope: String = if (arrayStart >= 0) {
            val arrayEnd = matchingClose(text, arrayStart)
            if (arrayEnd < 0) text.substring(arrayStart) else text.substring(arrayStart, arrayEnd + 1)
        } else {
            text
        }
        val objects = mutableListOf<String>()
        var i = 0
        while (i < scope.length) {
            if (scope[i] == '{') {
                val end = matchingClose(scope, i)
                if (end < 0) break
                objects += scope.substring(i, end + 1)
                i = end + 1
            } else {
                i++
            }
        }
        return objects
    }

    /** The first complete `{...}` object in [text], or null. */
    fun firstObject(text: String): String? {
        val start = text.indexOf('{')
        if (start < 0) return null
        val end = matchingClose(text, start)
        return if (end < 0) null else text.substring(start, end + 1)
    }

    /** Top-level `"key": rawValue` pairs of one JSON object; raw values unparsed. */
    fun fields(obj: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        var i = obj.indexOf('{')
        if (i < 0) return result
        i++
        while (i < obj.length) {
            i = skipWhitespaceAndCommas(obj, i)
            if (i >= obj.length || obj[i] == '}') break
            if (obj[i] != '"') break
            val (key, afterKey) = parseString(obj, i) ?: break
            i = skipWhitespace(obj, afterKey)
            if (i >= obj.length || obj[i] != ':') break
            i = skipWhitespace(obj, i + 1)
            if (i >= obj.length) break
            val valueEnd = valueEnd(obj, i)
            if (valueEnd <= i) break
            result[key] = obj.substring(i, valueEnd).trim()
            i = valueEnd
        }
        return result
    }

    fun stringField(fields: Map<String, String>, key: String): String? {
        val raw = fields[key] ?: return null
        if (!raw.startsWith("\"")) return null
        return parseString(raw, 0)?.first
    }

    fun longField(fields: Map<String, String>, key: String): Long? {
        val raw = fields[key] ?: return null
        return raw.toLongOrNull() ?: raw.toDoubleOrNull()?.toLong()
    }

    fun doubleField(fields: Map<String, String>, key: String): Double? =
        fields[key]?.toDoubleOrNull()?.takeIf { it.isFinite() }

    /** All string literals directly inside a JSON array text. */
    fun stringArray(raw: String): List<String> {
        val result = mutableListOf<String>()
        var i = 0
        while (i < raw.length) {
            if (raw[i] == '"') {
                val parsed = parseString(raw, i) ?: break
                result += parsed.first
                i = parsed.second
            } else {
                i++
            }
        }
        return result
    }

    /** Decoded string starting at the quote [start], plus index just past it. */
    private fun parseString(text: String, start: Int): Pair<String, Int>? {
        if (start >= text.length || text[start] != '"') return null
        val out = StringBuilder()
        var i = start + 1
        while (i < text.length) {
            val ch = text[i]
            when {
                ch == '"' -> return out.toString() to (i + 1)
                ch == '\\' && i + 1 < text.length -> {
                    when (val esc = text[i + 1]) {
                        '"' -> { out.append('"'); i += 2 }
                        '\\' -> { out.append('\\'); i += 2 }
                        '/' -> { out.append('/'); i += 2 }
                        'n' -> { out.append('\n'); i += 2 }
                        'r' -> { out.append('\r'); i += 2 }
                        't' -> { out.append('\t'); i += 2 }
                        'b' -> { out.append('\b'); i += 2 }
                        'f' -> { out.append('\u000C'); i += 2 }
                        'u' -> {
                            val hex = text.substring(i + 2, minOf(i + 6, text.length))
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
        return null // unterminated
    }

    /** Index of the bracket closing the one at [start], respecting strings. */
    private fun matchingClose(text: String, start: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val ch = text[i]
            when {
                escaped -> escaped = false
                inString && ch == '\\' -> escaped = true
                ch == '"' -> inString = !inString
                !inString && (ch == '{' || ch == '[') -> depth++
                !inString && (ch == '}' || ch == ']') -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return -1
    }

    /** Index just past the JSON value starting at [start]. */
    private fun valueEnd(text: String, start: Int): Int = when (text[start]) {
        '"' -> parseString(text, start)?.second ?: text.length
        '{', '[' -> {
            val end = matchingClose(text, start)
            if (end < 0) text.length else end + 1
        }
        else -> {
            var i = start
            while (i < text.length && text[i] != ',' && text[i] != '}' && text[i] != ']') i++
            i
        }
    }

    private fun skipWhitespace(text: String, from: Int): Int {
        var i = from
        while (i < text.length && text[i].isWhitespace()) i++
        return i
    }

    private fun skipWhitespaceAndCommas(text: String, from: Int): Int {
        var i = from
        while (i < text.length && (text[i].isWhitespace() || text[i] == ',')) i++
        return i
    }
}
