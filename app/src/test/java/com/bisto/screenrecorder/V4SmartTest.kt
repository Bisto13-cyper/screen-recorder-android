package com.bisto.screenrecorder

import com.bisto.screenrecorder.core.Chapter
import com.bisto.screenrecorder.core.ChapterHeuristic
import com.bisto.screenrecorder.core.EnergySample
import com.bisto.screenrecorder.core.SmartMeta
import com.bisto.screenrecorder.core.SmartMetaCodec
import com.bisto.screenrecorder.core.SmartText
import com.bisto.screenrecorder.core.TranscriptCodec
import com.bisto.screenrecorder.core.TranscriptSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V4SmartTest {

    private fun segment(startMs: Long, endMs: Long, text: String) =
        TranscriptSegment(startMs, endMs, text)

    // ---- TranscriptCodec: SRT ----

    @Test
    fun srtFormatIsNumberedWithCommaMillis() {
        val srt = TranscriptCodec.toSrt(
            listOf(
                segment(3_661_007, 3_662_500, "Later cue"),
                segment(0, 1_500, "Hello"),
            )
        )
        assertTrue(srt.contains("1\n00:00:00,000 --> 00:00:01,500\nHello"))
        assertTrue(srt.contains("2\n01:01:01,007 --> 01:01:02,500\nLater cue"))
    }

    @Test
    fun srtEnforcesEndAfterStartAndSkipsBlank() {
        val srt = TranscriptCodec.toSrt(
            listOf(
                segment(5_000, 5_000, "Degenerate"),
                segment(6_000, 7_000, "   "),
                segment(8_000, 7_500, "Backwards"),
            )
        )
        assertTrue(srt.contains("1\n00:00:05,000 --> 00:00:05,001\nDegenerate"))
        assertTrue(srt.contains("2\n00:00:08,000 --> 00:00:08,001\nBackwards"))
        assertEquals("", TranscriptCodec.toSrt(emptyList()))
    }

    @Test
    fun srtRoundTrip() {
        val segments = listOf(
            segment(0, 1_500, "Hello world"),
            segment(65_250, 67_000, "مرحبا بالعالم"),
            segment(3_661_007, 3_662_500, "Multi\nline cue"),
        )
        assertEquals(segments, TranscriptCodec.parseSrt(TranscriptCodec.toSrt(segments)))
    }

    @Test
    fun parseSrtIsTolerant() {
        val parsed = TranscriptCodec.parseSrt(
            """
            00:00:01.000 --> 00:00:02.500
            No index, dot millis

            7
            01:05,250 --> 01:07,000
            Minutes only
            second line

            garbage block without timing

            9
            not a timestamp --> also not
            skipped
            """.trimIndent()
        )
        assertEquals(
            listOf(
                segment(1_000, 2_500, "No index, dot millis"),
                segment(65_250, 67_000, "Minutes only\nsecond line"),
            ),
            parsed,
        )
        assertEquals(emptyList<TranscriptSegment>(), TranscriptCodec.parseSrt(""))
    }

    @Test
    fun plainTextUsesMmSsLines() {
        val text = TranscriptCodec.toPlainText(
            listOf(
                segment(65_000, 66_000, "One minute in"),
                segment(0, 900, "Start"),
                segment(3_661_000, 3_662_000, "Past the hour"),
                segment(2_000, 3_000, "  "),
            )
        )
        assertEquals(
            "[00:00] Start\n[01:05] One minute in\n[61:01] Past the hour",
            text,
        )
    }

    // ---- TranscriptCodec: JSON ----

    @Test
    fun segmentsJsonRoundTripArabicQuotesEscapes() {
        val segments = listOf(
            segment(0, 1_200, "قال \"مرحبا\" ثم غادر"),
            segment(1_200, 2_400, "back\\slash\nnewline\ttab 🎮"),
            segment(2_400, 3_000, ""),
        )
        assertEquals(
            segments,
            TranscriptCodec.decodeSegments(TranscriptCodec.encodeSegments(segments)),
        )
        assertEquals(
            emptyList<TranscriptSegment>(),
            TranscriptCodec.decodeSegments(TranscriptCodec.encodeSegments(emptyList())),
        )
    }

    @Test
    fun decodeSegmentsIsTolerant() {
        assertEquals(emptyList<TranscriptSegment>(), TranscriptCodec.decodeSegments(""))
        assertEquals(emptyList<TranscriptSegment>(), TranscriptCodec.decodeSegments("not json"))
        assertEquals(emptyList<TranscriptSegment>(), TranscriptCodec.decodeSegments("[1,2,3]"))
        val decoded = TranscriptCodec.decodeSegments(
            "[" +
                "{\"startMs\":2000,\"endMs\":1000,\"text\":\"end before start\",\"extra\":true}," +
                "{\"startMs\":\"oops\",\"endMs\":3000,\"text\":\"bad start\"}," +
                "{\"endMs\":3000,\"text\":\"missing start\"}," +
                "{\"startMs\":-500,\"endMs\":500.9}," +
                "{\"startMs\":4000,\"endMs\":5000,\"text\":\"ok\"}" +
                "]"
        )
        assertEquals(
            listOf(
                segment(0, 500, ""),
                segment(2_000, 2_000, "end before start"),
                segment(4_000, 5_000, "ok"),
            ),
            decoded,
        )
    }

    // ---- SmartText ----

    @Test
    fun keywordsRankByFrequencyAndDropStopwords() {
        assertEquals(
            listOf("bird", "cat", "dog"),
            SmartText.keywords("The cat and the dog. Cat! DOG? bird bird bird"),
        )
        // German stopwords go, the content word stays.
        assertEquals(listOf("katze"), SmartText.keywords("und die Katze ist hier"))
        // Short tokens and digits are not keywords.
        assertEquals(listOf("abc", "def"), SmartText.keywords("a an abc123def abc"))
        assertEquals(emptyList<String>(), SmartText.keywords("the and und die في من"))
        assertEquals(listOf("bird"), SmartText.keywords("bird bird cat", max = 1))
        assertEquals(emptyList<String>(), SmartText.keywords("bird bird", max = 0))
    }

    @Test
    fun keywordsKeepArabicWords() {
        assertEquals(
            listOf("المدرسة", "والطالب"),
            SmartText.keywords("في المدرسة المدرسة والطالب في المدرسة"),
        )
    }

    @Test
    fun suggestTitleFromKeywordsOrFallback() {
        val segments = listOf(
            segment(0, 1_000, "Kotlin kotlin KOTLIN android android compose"),
        )
        assertEquals("Kotlin Android Compose", SmartText.suggestTitle(segments, "2026-12-18"))
        assertEquals("2026-12-18", SmartText.suggestTitle(emptyList(), "2026-12-18"))
        assertEquals(
            "2026-12-18",
            SmartText.suggestTitle(listOf(segment(0, 1_000, "the and und")), "2026-12-18"),
        )
        // Arabic titles pass through unchanged (no case to title-case).
        assertEquals(
            "المدرسة الكبيرة",
            SmartText.suggestTitle(
                listOf(segment(0, 1_000, "المدرسة المدرسة الكبيرة")),
                "fallback",
            ),
        )
    }

    @Test
    fun autoTagsAndSearch() {
        val segments = listOf(
            segment(10_000, 11_000, "The Boss Fight begins"),
            segment(0, 1_000, "Welcome to the boss arena"),
            segment(20_000, 21_000, "Victory at last"),
        )
        assertEquals(listOf("boss"), SmartText.autoTags(segments, max = 1))
        // All query words must match, case-insensitively; chronological order.
        assertEquals(
            listOf(segments[1], segments[0]),
            SmartText.searchSegments(segments, "BOSS"),
        )
        assertEquals(
            listOf(segments[0]),
            SmartText.searchSegments(segments, "boss fight"),
        )
        assertEquals(
            emptyList<TranscriptSegment>(),
            SmartText.searchSegments(segments, "boss victory"),
        )
        assertEquals(emptyList<TranscriptSegment>(), SmartText.searchSegments(segments, "  "))
        assertTrue(SmartText.transcriptContains(segments, "arena"))
        assertFalse(SmartText.transcriptContains(segments, "arena victory"))
    }

    // ---- ChapterHeuristic: chapters ----

    @Test
    fun chaptersFromSilenceGaps() {
        val chapters = ChapterHeuristic.chapters(
            segments = listOf(
                segment(0, 2_000, "Welcome everyone today"),
                segment(10_000, 12_000, "Now the main topic here please"),
                segment(15_999, 17_000, "Short gap before this"),
            ),
            energy = emptyList(),
            durationMs = 30_000,
        )
        // 8 s gap -> chapter titled from the following segment; 3,999 ms gap -> none.
        assertEquals(listOf(Chapter(10_000, "Now the main topic here", "silence")), chapters)
    }

    @Test
    fun chaptersFromEnergyHighlightsClustered() {
        val energy = (0..60).map { second ->
            val rms = when (second) {
                30 -> 0.9f
                35 -> 0.85f // same cluster as 30 s (< 20 s apart)
                55 -> 0.95f
                else -> 0.1f
            }
            EnergySample(second * 1_000L, rms)
        }
        val chapters = ChapterHeuristic.chapters(emptyList(), energy, durationMs = 60_000)
        assertEquals(
            listOf(
                Chapter(30_000, "Highlight", "highlight"),
                Chapter(55_000, "Highlight", "highlight"),
            ),
            chapters,
        )
        // Constant loud audio has no outliers, so no highlights.
        val flat = (0..30).map { EnergySample(it * 1_000L, 0.9f) }
        assertEquals(
            emptyList<Chapter>(),
            ChapterHeuristic.chapters(emptyList(), flat, durationMs = 30_000),
        )
    }

    @Test
    fun chaptersFromEnergySilenceWithoutSegments() {
        val energy = (0..20).map { second ->
            EnergySample(second * 1_000L, if (second in 5..10) 0.01f else 0.2f)
        }
        val chapters = ChapterHeuristic.chapters(emptyList(), energy, durationMs = 30_000)
        assertEquals(listOf(Chapter(11_000, "New section", "silence")), chapters)
    }

    @Test
    fun chaptersIntroDedupeAndCap() {
        val chapters = ChapterHeuristic.chapters(
            segments = listOf(
                segment(0, 1_000, "Intro talk"),
                segment(6_000, 8_000, "After a gap"),
            ),
            energy = emptyList(),
            durationMs = 120_000,
        )
        assertEquals(Chapter(0, "Intro", "topic"), chapters.first())
        assertEquals(Chapter(6_000, "After a gap", "silence"), chapters[1])

        // A silence chapter within 5 s of the Intro is deduplicated away.
        val deduped = ChapterHeuristic.chapters(
            segments = listOf(
                segment(0, 500, "Hi"),
                segment(4_500, 6_000, "Too close to intro"),
            ),
            energy = emptyList(),
            durationMs = 120_000,
        )
        assertEquals(listOf(Chapter(0, "Intro", "topic")), deduped)

        // Cap: intro + a silence chapter every 10 s, capped at 50.
        val many = (0 until 60).map { index ->
            segment(index * 10_000L, index * 10_000L + 1_000, "Part $index begins")
        }
        val capped = ChapterHeuristic.chapters(many, emptyList(), durationMs = 700_000)
        assertEquals(50, capped.size)
        assertEquals(Chapter(0, "Intro", "topic"), capped.first())
    }

    // ---- ChapterHeuristic: silence / keep ranges ----

    @Test
    fun silenceRangesLeadingGapTrailingWithPad() {
        val remove = ChapterHeuristic.silenceRanges(
            segments = listOf(
                segment(5_000, 10_000, "First speech"),
                segment(20_000, 25_000, "Second speech"),
            ),
            energy = emptyList(),
            durationMs = 40_000,
        )
        assertEquals(
            listOf(0L..4_700L, 10_300L..19_700L, 25_300L..40_000L),
            remove,
        )
        assertEquals(
            listOf(4_700L..10_300L, 19_700L..25_300L),
            ChapterHeuristic.keepRanges(40_000, remove),
        )
    }

    @Test
    fun silenceRangesIgnoreShortGapsAndUnknownSpeech() {
        // All silences below the 2.5 s minimum.
        assertEquals(
            emptyList<LongRange>(),
            ChapterHeuristic.silenceRanges(
                segments = listOf(
                    segment(1_000, 5_000, "One"),
                    segment(6_000, 9_000, "Two"),
                ),
                energy = emptyList(),
                durationMs = 10_000,
            ),
        )
        // No speech known at all: never trim everything.
        assertEquals(
            emptyList<LongRange>(),
            ChapterHeuristic.silenceRanges(emptyList(), emptyList(), durationMs = 60_000),
        )
        val allSilent = (0..20).map { EnergySample(it * 1_000L, 0.001f) }
        assertEquals(
            emptyList<LongRange>(),
            ChapterHeuristic.silenceRanges(emptyList(), allSilent, durationMs = 20_000),
        )
    }

    @Test
    fun silenceRangesFromEnergyWithoutSegments() {
        val energy = (0..20).map { second ->
            EnergySample(second * 1_000L, if (second in 8..12) 0.2f else 0.01f)
        }
        // Speech 8,000..13,000 (last active sample covers until the next one).
        assertEquals(
            listOf(0L..7_700L, 13_300L..20_000L),
            ChapterHeuristic.silenceRanges(emptyList(), energy, durationMs = 20_000),
        )
    }

    @Test
    fun keepRangesComplementMergingAndMinimumLength() {
        assertEquals(
            listOf(0L..40_000L),
            ChapterHeuristic.keepRanges(40_000, emptyList()),
        )
        // Overlapping remove ranges merge; short keep slivers are dropped.
        assertEquals(
            listOf(10_000L..40_000L),
            ChapterHeuristic.keepRanges(
                40_000,
                listOf(2_000L..9_000L, 0L..3_000L, 8_500L..10_000L),
            ),
        )
        assertEquals(
            emptyList<LongRange>(),
            ChapterHeuristic.keepRanges(40_000, listOf(0L..39_800L)),
        )
        assertEquals(emptyList<LongRange>(), ChapterHeuristic.keepRanges(0, emptyList()))
    }

    // ---- SmartMetaCodec ----

    @Test
    fun smartMetaRoundTrip() {
        val meta = SmartMeta(
            tags = listOf("kotlin", "المدرسة", "boss fight"),
            chapters = listOf(
                Chapter(0, "Intro", "topic"),
                Chapter(30_000, "He said \"kind\":\"manual\" loudly", "highlight"),
                Chapter(60_000, "ملاحظة مهمة", "manual"),
            ),
            energy = listOf(
                EnergySample(0, 0.1f),
                EnergySample(1_000, 0.35f),
                EnergySample(2_000, 0.9f),
            ),
        )
        assertEquals(meta, SmartMetaCodec.decode(SmartMetaCodec.encode(meta)))
        assertEquals(SmartMeta(), SmartMetaCodec.decode(SmartMetaCodec.encode(SmartMeta())))
    }

    @Test
    fun smartMetaDecodeIsTolerant() {
        assertEquals(SmartMeta(), SmartMetaCodec.decode(""))
        assertEquals(SmartMeta(), SmartMetaCodec.decode("not json at all"))
        assertEquals(SmartMeta(), SmartMetaCodec.decode("{}"))
        val decoded = SmartMetaCodec.decode(
            "{\"tags\":[\"alpha\",\" alpha \",\"\",\"beta\"]," +
                "\"chapters\":[{\"atMs\":5000,\"title\":\"Mystery\",\"kind\":\"weird\"}," +
                "{\"title\":\"no position\",\"kind\":\"manual\"}]," +
                "\"energy\":[{\"atMs\":1000,\"rms\":0.5},{\"atMs\":2000}]}"
        )
        assertEquals(listOf("alpha", "beta"), decoded.tags)
        assertEquals(listOf(Chapter(5_000, "Mystery", "topic")), decoded.chapters)
        assertEquals(listOf(EnergySample(1_000, 0.5f)), decoded.energy)
    }
}
