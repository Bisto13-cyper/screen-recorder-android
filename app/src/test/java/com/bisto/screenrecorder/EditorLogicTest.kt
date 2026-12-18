package com.bisto.screenrecorder

import com.bisto.screenrecorder.core.Bookmark
import com.bisto.screenrecorder.core.BookmarkStore
import com.bisto.screenrecorder.editor.VideoEditor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-logic tests for the V2 editor/library pieces (no Android runtime). */
class EditorLogicTest {

    // ---- TrimRange ----

    @Test
    fun trimRangeValidAsIs() {
        val range = VideoEditor.TrimRange(1_000, 5_000)
        assertNull(range.validate(10_000))
        assertEquals(range, range.normalized(10_000))
        assertEquals(4_000, range.lengthMs)
    }

    @Test
    fun trimRangeNormalizedClampsToDuration() {
        assertEquals(
            VideoEditor.TrimRange(0, 10_000),
            VideoEditor.TrimRange(-5_000, 99_000).normalized(10_000),
        )
        // Reversed endpoints are swapped.
        assertEquals(
            VideoEditor.TrimRange(2_000, 8_000),
            VideoEditor.TrimRange(8_000, 2_000).normalized(10_000),
        )
    }

    @Test
    fun trimRangeNormalizedEnforcesMinimumLength() {
        // Too short in the middle: end is stretched to the 500 ms minimum.
        assertEquals(
            VideoEditor.TrimRange(5_000, 5_500),
            VideoEditor.TrimRange(5_000, 5_100).normalized(10_000),
        )
        // Too short at the very end: start is shifted back instead.
        assertEquals(
            VideoEditor.TrimRange(9_500, 10_000),
            VideoEditor.TrimRange(9_900, 10_000).normalized(10_000),
        )
        // Zero-length range still becomes a minimum-length clip.
        assertEquals(
            VideoEditor.TrimRange(0, 500),
            VideoEditor.TrimRange(0, 0).normalized(10_000),
        )
    }

    @Test
    fun trimRangeRejectsTooShortRecording() {
        assertNull(VideoEditor.TrimRange(0, 400).normalized(400))
        assertTrue(VideoEditor.TrimRange(0, 400).validate(400) != null)
    }

    @Test
    fun trimRangeValidateReportsProblems() {
        assertTrue(VideoEditor.TrimRange(-1, 5_000).validate(10_000) != null)
        assertTrue(VideoEditor.TrimRange(0, 10_001).validate(10_000) != null)
        assertTrue(VideoEditor.TrimRange(5_000, 5_000).validate(10_000) != null)
        assertTrue(VideoEditor.TrimRange(5_000, 5_499).validate(10_000) != null)
        assertNull(VideoEditor.TrimRange(5_000, 5_500).validate(10_000))
    }

    // ---- Rotation / output names ----

    @Test
    fun normalizedRotationAcceptsQuarterTurnsOnly() {
        assertEquals(0, VideoEditor.normalizedRotation(0))
        assertEquals(90, VideoEditor.normalizedRotation(90))
        assertEquals(180, VideoEditor.normalizedRotation(180))
        assertEquals(270, VideoEditor.normalizedRotation(-90))
        assertEquals(90, VideoEditor.normalizedRotation(450))
        assertNull(VideoEditor.normalizedRotation(45))
        assertNull(VideoEditor.normalizedRotation(1))
    }

    @Test
    fun outputNamesDeriveFromDisplayName() {
        assertEquals("Game_trim.mp4", VideoEditor.trimmedName("Game.mp4"))
        assertEquals("Game_trim.mp4", VideoEditor.trimmedName("Game"))
        assertEquals("my.clip_trim.mp4", VideoEditor.trimmedName("my.clip.mp4"))
        assertEquals("recording_trim.mp4", VideoEditor.trimmedName(null))
        assertEquals("recording_trim.mp4", VideoEditor.trimmedName("  "))
        assertEquals("Game_rot90.mp4", VideoEditor.rotatedName("Game.mp4", 90))
        assertEquals("Game_rot270.mp4", VideoEditor.rotatedName("Game.mp4", -90))
        assertEquals("Game_frame_1500ms.png", VideoEditor.frameName("Game.mp4", 1_500))
        assertEquals("Game_frame_0ms.png", VideoEditor.frameName("Game.mp4", -5))
    }

    // ---- Bookmark JSON ----

    @Test
    fun bookmarkEncodeDecodeRoundTrip() {
        val bookmarks = listOf(
            Bookmark(65_000, "Boss fight"),
            Bookmark(1_000, "Intro"),
            Bookmark(3_600_000, "Ending \"credits\" \\o/"),
        )
        val decoded = BookmarkStore.decodeBookmarks(
            BookmarkStore.encodeBookmarks(bookmarks))
        // Sorted by position, labels intact including quotes/backslash.
        assertEquals(
            listOf(
                Bookmark(1_000, "Intro"),
                Bookmark(65_000, "Boss fight"),
                Bookmark(3_600_000, "Ending \"credits\" \\o/"),
            ),
            decoded,
        )
    }

    @Test
    fun bookmarkRoundTripEscapesAndUnicode() {
        val bookmarks = listOf(
            Bookmark(500, "line1\nline2\ttab"),
            Bookmark(700, "علامة 🔖"),
            Bookmark(900, "braces { } and \"atMs\": 5 trick"),
        )
        assertEquals(
            bookmarks,
            BookmarkStore.decodeBookmarks(BookmarkStore.encodeBookmarks(bookmarks)),
        )
    }

    @Test
    fun bookmarkDecodeToleratesGarbage() {
        assertEquals(emptyList<Bookmark>(), BookmarkStore.decodeBookmarks(""))
        assertEquals(emptyList<Bookmark>(), BookmarkStore.decodeBookmarks("not json"))
        assertEquals(emptyList<Bookmark>(), BookmarkStore.decodeBookmarks("[]"))
        // Malformed entries are skipped, valid ones kept, unknown fields ignored.
        val json = """[{"label":"no time"},{"atMs":"x","label":"bad"},""" +
            """{"atMs":2000,"label":"ok","extra":true},{"atMs":-50,"label":"neg"}]"""
        assertEquals(
            listOf(Bookmark(0, "neg"), Bookmark(2_000, "ok")),
            BookmarkStore.decodeBookmarks(json),
        )
        // Missing label decodes as blank, whitespace is fine.
        assertEquals(
            listOf(Bookmark(42, "")),
            BookmarkStore.decodeBookmarks("""[ { "atMs" : 42 } ]"""),
        )
    }

    @Test
    fun bookmarkEncodeEmptyIsEmptyArray() {
        assertEquals("[]", BookmarkStore.encodeBookmarks(emptyList()))
    }

    // ---- Sidecar file name sanitizing ----

    @Test
    fun sanitizeFileName() {
        assertEquals("Game.mp4", BookmarkStore.sanitizeFileName("Game.mp4"))
        assertEquals("my_clip_1.mp4", BookmarkStore.sanitizeFileName("my clip/1.mp4"))
        assertEquals("a_b_c", BookmarkStore.sanitizeFileName("a:b*c"))
        assertEquals("recording", BookmarkStore.sanitizeFileName(""))
        assertEquals("recording", BookmarkStore.sanitizeFileName("   "))
        assertEquals("recording", BookmarkStore.sanitizeFileName("///"))
        assertTrue(BookmarkStore.sanitizeFileName("x".repeat(300)).length <= 100)
        assertTrue('/' !in BookmarkStore.sanitizeFileName("../etc/passwd"))
    }
}
