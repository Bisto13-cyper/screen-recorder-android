package com.bisto.screenrecorder

import com.bisto.screenrecorder.editor.CaptionSize
import com.bisto.screenrecorder.editor.CaptionStyle
import com.bisto.screenrecorder.editor.DeletedRange
import com.bisto.screenrecorder.editor.EditOps
import com.bisto.screenrecorder.editor.EditSession
import com.bisto.screenrecorder.editor.EditSessionCodec
import com.bisto.screenrecorder.editor.ExportPreset
import com.bisto.screenrecorder.editor.ExportPresets
import com.bisto.screenrecorder.editor.FilterPreset
import com.bisto.screenrecorder.editor.TextOverlay
import com.bisto.screenrecorder.editor.TimeMap
import com.bisto.screenrecorder.editor.AudioWaveform
import com.bisto.screenrecorder.editor.TimelineThumbnails
import com.bisto.screenrecorder.editor.UndoStack
import com.bisto.screenrecorder.editor.WaveformAccumulator
import com.bisto.screenrecorder.editor.WaveformMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-logic tests for the Recorder 1.5.0 editor-efficiency slice:
 * waveform peak bucketing, export presets, edit ops + undo/redo,
 * ripple-delete segment maths, the source->output time map, draft JSON
 * round-trip, and thumbnail strip times. No Android runtime.
 */
class EditorEfficiencyTest {

    // ---- Waveform peak bucketing ----

    @Test
    fun bucketPeaksPicksMaxPerBucket() {
        val samples = floatArrayOf(
            0.1f, -0.5f, 0.2f, 0.0f,   // bucket 0 -> 0.5
            0.9f, 0.1f, -0.3f, 0.2f,   // bucket 1 -> 0.9
        )
        val peaks = WaveformMath.bucketPeaks(samples, buckets = 2)
        assertEquals(2, peaks.size)
        assertEquals(0.5f, peaks[0], 0.0001f)
        assertEquals(0.9f, peaks[1], 0.0001f)
    }

    @Test
    fun bucketPeaksEdgeCases() {
        assertEquals(0, WaveformMath.bucketPeaks(floatArrayOf(1f), 0).size)
        val empty = WaveformMath.bucketPeaks(FloatArray(0), 4)
        assertTrue(empty.all { it == 0f })
        // More buckets than samples: peaks land in spread buckets, rest 0.
        val sparse = WaveformMath.bucketPeaks(floatArrayOf(1f), 4)
        assertEquals(1f, sparse.max(), 0.0001f)
        // Over-range samples clamp to 1.
        val clamped = WaveformMath.bucketPeaks(floatArrayOf(2.5f), 1)
        assertEquals(1f, clamped[0], 0.0001f)
    }

    @Test
    fun waveformCacheFormatIsLocaleIndependent() {
        // Regression: "%.4f".format under a comma-decimal locale wrote
        // "0,5000", corrupting the comma-joined cache. Encode must
        // always use '.' and round-trip through decode.
        val previous = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY)
            val encoded = AudioWaveform.encodePeaks(
                floatArrayOf(0.5f, 0.25f, 1f, 0f))
            assertEquals("0.5000,0.2500,1.0000,0.0000", encoded)
            val decoded = AudioWaveform.decodePeaks(encoded, buckets = 4)
            assertNotNull(decoded)
            assertEquals(0.5f, decoded!![0], 0.0001f)
            assertEquals(1f, decoded[2], 0.0001f)
            // Wrong bucket count / junk does not decode.
            assertNull(AudioWaveform.decodePeaks(encoded, buckets = 3))
            assertNull(AudioWaveform.decodePeaks("junk", buckets = 1))
        } finally {
            java.util.Locale.setDefault(previous)
        }
    }

    @Test
    fun normalizeScalesToLoudestBucket() {
        val normalized = WaveformMath.normalize(floatArrayOf(0.25f, 0.5f, 0f))
        assertEquals(0.5f, normalized[0], 0.0001f)
        assertEquals(1f, normalized[1], 0.0001f)
        assertEquals(0f, normalized[2], 0.0001f)
        // Silence stays silence (no divide-by-zero blowup).
        assertTrue(WaveformMath.normalize(floatArrayOf(0f, 0f))
            .all { it == 0f })
    }

    @Test
    fun accumulatorBucketsByFrameOffsetAndChannels() {
        // 1000 frames total, 10 buckets -> 100 frames per bucket.
        val accumulator = WaveformAccumulator(bucketCount = 10,
            totalFrames = 1000)
        // Stereo chunk starting at frame 200 (bucket 2): right channel hot.
        val chunk = ShortArray(4) // 2 frames
        chunk[0] = 1000; chunk[1] = 32767
        chunk[2] = 0; chunk[3] = 0
        accumulator.addPcm16(chunk, chunk.size, channels = 2, startFrame = 200)
        // Float chunk in bucket 5 at half scale.
        accumulator.addPcmFloat(floatArrayOf(0.25f), 1, channels = 1,
            startFrame = 550)
        val peaks = accumulator.result(normalized = false)
        assertEquals(1f, peaks[2], 0.001f)
        assertEquals(0.25f, peaks[5], 0.0001f)
        assertEquals(0f, peaks[0], 0.0001f)
        // Normalized: bucket 5 becomes 0.25 of the loudest.
        val normalized = accumulator.result()
        assertEquals(1f, normalized[2], 0.001f)
        assertEquals(0.25f, normalized[5], 0.001f)
    }

    @Test
    fun accumulatorIgnoresOutOfRangeAndBadInput() {
        val accumulator = WaveformAccumulator(bucketCount = 4,
            totalFrames = 100)
        accumulator.addPcm16(ShortArray(2), 2, channels = 0, startFrame = 0)
        accumulator.addPcmFloat(floatArrayOf(1f), 1, channels = 1,
            startFrame = -50)
        assertTrue(accumulator.result(normalized = false).all { it == 0f })
        // Frames past the end clamp into the last bucket, not crash.
        accumulator.addPcmFloat(floatArrayOf(0.8f), 1, channels = 1,
            startFrame = 10_000)
        assertEquals(0.8f, accumulator.result(normalized = false)[3], 0.0001f)
    }

    // ---- Export presets ----

    @Test
    fun presetGeometryAndCaps() {
        val session = EditSession()
        val whatsapp = ExportPresets.plan(
            ExportPreset.WHATSAPP, "Game.mp4", session)
        assertEquals(1280, whatsapp.maxLongEdge)
        assertEquals(2_500_000, whatsapp.bitrateCapBps)
        assertEquals(30, whatsapp.fpsCap)
        assertTrue(whatsapp.needsReencode)
        assertEquals("Game_whatsapp.mp4", whatsapp.outputName)

        val shorts = ExportPresets.plan(ExportPreset.SHORTS, "Game.mp4", session)
        assertEquals(1920, shorts.maxLongEdge)
        assertEquals("9:16", shorts.aspect.label)
        assertEquals("Game_shorts.mp4", shorts.outputName)

        val tiktok = ExportPresets.plan(ExportPreset.TIKTOK, null, session)
        assertEquals("recording_tiktok.mp4", tiktok.outputName)
        assertTrue(tiktok.needsReencode)
    }

    @Test
    fun originalPresetIsLosslessUntilEffectsOrMusic() {
        val trimOnly = EditSession(trimStartMs = 1_000, trimEndMs = 9_000,
            splitPointsMs = listOf(5_000),
            deletedRanges = listOf(DeletedRange(5_000, 9_000)))
        assertFalse(ExportPresets.plan(
            ExportPreset.ORIGINAL, "a.mp4", trimOnly).needsReencode)

        val withFilter = trimOnly.copy(filter = FilterPreset.WARM)
        assertTrue(ExportPresets.plan(
            ExportPreset.ORIGINAL, "a.mp4", withFilter).needsReencode)

        val withText = trimOnly.copy(texts = listOf(
            TextOverlay(id = 1, text = "hi")))
        assertTrue(ExportPresets.plan(
            ExportPreset.ORIGINAL, "a.mp4", withText).needsReencode)

        val withCaptions = trimOnly.copy(
            caption = CaptionStyle(enabled = true))
        assertTrue(ExportPresets.plan(
            ExportPreset.ORIGINAL, "a.mp4", withCaptions).needsReencode)

        val withMusic = trimOnly.copy(musicUri = "content://music/1")
        assertTrue(ExportPresets.plan(
            ExportPreset.ORIGINAL, "a.mp4", withMusic).needsReencode)
    }

    // ---- Segments, split, ripple delete ----

    @Test
    fun segmentsCutAtSplitsInsideTrim() {
        val session = EditSession(
            trimStartMs = 1_000, trimEndMs = 9_000,
            splitPointsMs = listOf(3_000, 6_000, 20_000))
        val segments = session.segments(durationMs = 10_000)
        assertEquals(3, segments.size)
        assertEquals(1_000L, segments[0].startMs)
        assertEquals(3_000L, segments[0].endMs)
        assertEquals(9_000L, segments[2].endMs)
        assertTrue(segments.none { it.deleted })
    }

    @Test
    fun addSplitRejectsTooCloseToEdgesOrSplits() {
        val session = EditSession()
        val split = EditOps.addSplit(session, atMs = 5_000, durationMs = 10_000)
        assertEquals(listOf(5_000L), split.splitPointsMs)
        // Too close to start / end / existing split: unchanged.
        assertEquals(split, EditOps.addSplit(split, 100, 10_000))
        assertEquals(split, EditOps.addSplit(split, 9_900, 10_000))
        assertEquals(split, EditOps.addSplit(split, 5_100, 10_000))
        assertEquals(session, EditOps.addSplit(session, 5_000, 0))
    }

    @Test
    fun rippleDeleteMiddleSegmentJoinsNeighbours() {
        var session = EditSession()
        session = EditOps.addSplit(session, 3_000, 10_000)
        session = EditOps.addSplit(session, 6_000, 10_000)
        session = EditOps.rippleDeleteSegmentAt(session, atMs = 4_500,
            durationMs = 10_000)
        val segments = session.segments(10_000)
        assertEquals(listOf(false, true, false), segments.map { it.deleted })
        // Keep ranges are the two survivors, not merged across the gap.
        assertEquals(
            listOf(0L..3_000L, 6_000L..10_000L),
            session.keepRanges(10_000))
        // Restore brings it back; keep ranges merge into one.
        val restored = EditOps.restoreSegmentAt(session, 4_500, 10_000)
        assertEquals(listOf(0L..10_000L), restored.keepRanges(10_000))
    }

    @Test
    fun rippleDeleteRefusesLastSurvivingSegment() {
        val session = EditSession()
        // One segment only: deleting it would leave nothing.
        assertEquals(session,
            EditOps.rippleDeleteSegmentAt(session, 5_000, 10_000))
        var split = EditOps.addSplit(session, 5_000, 10_000)
        split = EditOps.rippleDeleteSegmentAt(split, 2_500, 10_000)
        assertEquals(listOf(5_000L..10_000L), split.keepRanges(10_000))
        // Now the survivor cannot be deleted either.
        assertEquals(split,
            EditOps.rippleDeleteSegmentAt(split, 7_500, 10_000))
    }

    @Test
    fun keepRangesAfterRemovingSplitNextToDeletedSegment() {
        // Splits at 5s/10s of 15s, middle ripple-deleted, then a split
        // removed: the deleted 5s must still be cut exactly (the old
        // segment-centre marking kept or dropped 10s wholesale).
        var session = EditSession()
        session = EditOps.addSplit(session, 5_000, 15_000)
        session = EditOps.addSplit(session, 10_000, 15_000)
        session = EditOps.rippleDeleteSegmentAt(session, 7_500, 15_000)
        assertEquals(
            listOf(0L..5_000L, 10_000L..15_000L),
            session.keepRanges(15_000))

        val removedLeft = EditOps.removeSplit(session, 5_000)
        assertEquals(
            listOf(0L..5_000L, 10_000L..15_000L),
            removedLeft.keepRanges(15_000))
        // Merged 0-10s segment is partly (not fully) deleted.
        val mergedLeft = removedLeft.segments(15_000)
        assertEquals(2, mergedLeft.size)
        assertFalse(mergedLeft[0].deleted)
        assertTrue(mergedLeft[0].partiallyDeleted)

        val removedRight = EditOps.removeSplit(session, 10_000)
        assertEquals(
            listOf(0L..5_000L, 10_000L..15_000L),
            removedRight.keepRanges(15_000))
        val mergedRight = removedRight.segments(15_000)
        assertFalse(mergedRight[1].deleted)
        assertTrue(mergedRight[1].partiallyDeleted)

        // Removing both splits: still exactly the middle cut out.
        val noSplits = EditOps.removeSplit(removedLeft, 10_000)
        assertEquals(
            listOf(0L..5_000L, 10_000L..15_000L),
            noSplits.keepRanges(15_000))

        // Restore on a partly deleted merged segment brings it back.
        val restored = EditOps.restoreSegmentAt(removedLeft, 2_500, 15_000)
        assertEquals(listOf(0L..15_000L), restored.keepRanges(15_000))
    }

    @Test
    fun keepRangesSubtractsPartialOverlapsAndTrim() {
        // Deleted range straddling the trim edges / overlapping splits.
        val session = EditSession(
            trimStartMs = 2_000, trimEndMs = 12_000,
            splitPointsMs = listOf(6_000),
            deletedRanges = listOf(
                DeletedRange(0, 3_000), DeletedRange(5_000, 7_000),
                DeletedRange(11_000, 20_000)))
        assertEquals(
            listOf(3_000L..5_000L, 7_000L..11_000L),
            session.keepRanges(15_000))
        // Everything deleted -> empty (export must refuse).
        val allGone = EditSession(
            deletedRanges = listOf(DeletedRange(0, 15_000)))
        assertTrue(allGone.keepRanges(15_000).isEmpty())
        assertTrue(allGone.segments(15_000).single().deleted)
    }

    @Test
    fun trimWindowAndSetTrim() {
        val session = EditSession(trimStartMs = 2_000, trimEndMs = 0)
        assertEquals(2_000L..10_000L, session.trimWindow(10_000))
        val trimmed = EditOps.setTrim(session, 1_000, 10_000, 10_000)
        assertEquals(1_000L, trimmed.trimStartMs)
        assertEquals(0L, trimmed.trimEndMs) // "to the end" stored as 0
        // Too-short trim is a no-op.
        assertEquals(session, EditOps.setTrim(session, 5_000, 5_100, 10_000))
    }

    // ---- TimeMap ----

    @Test
    fun timeMapMapsKeptAndRejectsDeleted() {
        val map = TimeMap(listOf(0L..3_000L, 6_000L..10_000L))
        assertEquals(7_000L, map.totalOutputMs)
        assertEquals(0L, map.mapMs(0))
        assertEquals(2_999L, map.mapMs(2_999))
        assertNull(map.mapMs(4_500)) // ripple-deleted middle
        assertEquals(3_000L, map.mapMs(6_000)) // join point
        assertEquals(7_000L, map.mapMs(10_000))
        assertNull(map.mapMs(10_001))
        assertTrue(map.isKept(6_500))
        assertFalse(map.isKept(3_500))
    }

    @Test
    fun timeMapNormalizesOverlappingRanges() {
        val map = TimeMap(listOf(5_000L..8_000L, 0L..6_000L, 9_000L..9_000L))
        assertEquals(listOf(0L..8_000L), map.ranges)
        assertEquals(8_000L, map.totalOutputMs)
        assertEquals(0L, TimeMap(emptyList()).totalOutputMs)
        assertNull(TimeMap(emptyList()).mapMs(0))
    }

    // ---- Undo / redo ----

    @Test
    fun undoRedoWalksEditHistory() {
        val stack = UndoStack(EditSession())
        assertFalse(stack.canUndo)
        var session = EditOps.addSplit(stack.current, 3_000, 10_000)
        stack.push(session)
        session = EditOps.setFilter(session, FilterPreset.MONO)
        stack.push(session)
        session = EditOps.addText(session,
            TextOverlay(id = 1, text = "Title", startMs = 0, endMs = 2_000))
        stack.push(session)
        assertTrue(stack.canUndo)
        assertFalse(stack.canRedo)

        stack.undo() // text gone
        assertTrue(stack.current.texts.isEmpty())
        assertEquals(FilterPreset.MONO, stack.current.filter)
        stack.undo() // filter gone
        assertEquals(FilterPreset.NONE, stack.current.filter)
        assertEquals(listOf(3_000L), stack.current.splitPointsMs)
        assertTrue(stack.canRedo)

        stack.redo() // filter back
        assertEquals(FilterPreset.MONO, stack.current.filter)

        // A fresh edit clears the redo branch.
        stack.push(EditOps.setFilter(stack.current, FilterPreset.WARM))
        assertFalse(stack.canRedo)
        assertEquals(FilterPreset.WARM, stack.current.filter)

        // Pushing an equal session is not a history step.
        val depth = stack.undoDepth
        stack.push(stack.current)
        assertEquals(depth, stack.undoDepth)

        // Undo past the beginning is a safe no-op.
        while (stack.canUndo) stack.undo()
        assertEquals(EditSession(), stack.current)
        assertEquals(EditSession(), stack.undo())
    }

    @Test
    fun undoStackCapacityIsBounded() {
        val stack = UndoStack(0, capacity = 3)
        for (value in 1..10) stack.push(value)
        assertEquals(10, stack.current)
        assertEquals(3, stack.undoDepth)
        stack.undo(); stack.undo(); stack.undo()
        assertEquals(7, stack.current)
        assertFalse(stack.canUndo)
    }

    @Test
    fun editOpsTextAndCaptionAndMusic() {
        var session = EditSession()
        session = EditOps.addText(session,
            TextOverlay(id = 7, text = "  ", xNorm = 2f))
        assertTrue(session.texts.isEmpty()) // blank text rejected
        session = EditOps.addText(session,
            TextOverlay(id = 7, text = "Hello", xNorm = 2f, yNorm = -1f,
                startMs = 1_000, endMs = 3_000))
        assertEquals(1, session.texts.size)
        assertEquals(1f, session.texts[0].xNorm, 0.0001f) // clamped
        assertEquals(0f, session.texts[0].yNorm, 0.0001f)
        assertTrue(session.texts[0].isActiveAt(2_000))
        assertFalse(session.texts[0].isActiveAt(3_000))
        session = EditOps.removeText(session, 7)
        assertTrue(session.texts.isEmpty())

        session = EditOps.setCaption(session, CaptionStyle(
            enabled = true, size = CaptionSize.LARGE, atBottom = false))
        assertTrue(session.hasVisualEffects)
        session = EditOps.setMusic(session, "content://audio/9", "song.mp3")
        assertEquals("song.mp3", session.musicName)
        session = EditOps.setVolumes(session, 9f, Float.NaN)
        assertEquals(1.5f, session.musicVolume, 0.0001f) // clamped
        assertEquals(1f, session.originalVolume, 0.0001f) // NaN -> fallback
        session = EditOps.setMusic(session, null, "")
        assertNull(session.musicUri)
    }

    // ---- Draft JSON ----

    @Test
    fun draftJsonRoundTripsFullSession() {
        val session = EditSession(
            trimStartMs = 1_500,
            trimEndMs = 42_000,
            splitPointsMs = listOf(10_000, 25_000),
            deletedRanges = listOf(DeletedRange(10_000, 25_000)),
            texts = listOf(TextOverlay(
                id = 99, text = "Quote \"and\" \\ slash\nnewline ☃",
                xNorm = 0.25f, yNorm = 0.8f, startMs = 2_000, endMs = 6_000,
                sizeFraction = 0.07f,
                colorArgb = 0xFFFFEB3B.toInt(),
                backgroundArgb = 0x66000000)),
            filter = FilterPreset.COOL,
            caption = CaptionStyle(
                enabled = true, size = CaptionSize.SMALL,
                textColorArgb = 0xFF22D3EE.toInt(),
                backgroundArgb = 0, atBottom = false),
            musicUri = "content://com.android.providers.media.documents/" +
                "document/audio%3A123",
            musicName = "voice over.m4a",
            musicVolume = 0.35f,
            originalVolume = 1.2f,
            preset = ExportPreset.SHORTS,
        )
        val decoded = EditSessionCodec.decode(EditSessionCodec.encode(session))
        assertNotNull(decoded)
        assertEquals(session, decoded)
    }

    @Test
    fun draftJsonToleratesCorruptAndPartialInput() {
        assertNull(EditSessionCodec.decode("not json"))
        assertNull(EditSessionCodec.decode(""))
        assertNull(EditSessionCodec.decode("[1,2,3]"))
        // Partial / unknown fields fall back to defaults.
        val partial = EditSessionCodec.decode(
            """{"v":99,"filter":"NOPE","trimStartMs":500,"future":true}""")
        assertNotNull(partial)
        assertEquals(500L, partial!!.trimStartMs)
        assertEquals(FilterPreset.NONE, partial.filter)
        assertEquals(ExportPreset.ORIGINAL, partial.preset)
        // Default session round-trips too.
        assertEquals(EditSession(),
            EditSessionCodec.decode(EditSessionCodec.encode(EditSession())))
    }

    // ---- Thumbnail strip times ----

    @Test
    fun thumbnailTimesAreSliceCentres() {
        val times = TimelineThumbnails.times(durationMs = 24_000, count = 24)
        assertEquals(24, times.size)
        assertEquals(500L, times.first())
        assertEquals(23_500L, times.last())
        assertTrue(times.zipWithNext().all { (a, b) -> b > a })
        assertTrue(TimelineThumbnails.times(0).isEmpty())
        assertTrue(TimelineThumbnails.times(10_000, 0).isEmpty())
    }

    @Test
    fun filterPresetsHaveSaneParams() {
        assertEquals(0f, FilterPreset.NONE.brightness, 0.0001f)
        assertEquals(1f, FilterPreset.MONO.grayscale, 0.0001f)
        assertTrue(FilterPreset.WARM.temperature > 0f)
        assertTrue(FilterPreset.COOL.temperature < 0f)
        assertTrue(FilterPreset.VIVID.saturation > 1f)
        assertTrue(FilterPreset.CONTRAST.contrast > 1f)
        assertTrue(FilterPreset.BRIGHT.brightness > 0f)
    }
}
