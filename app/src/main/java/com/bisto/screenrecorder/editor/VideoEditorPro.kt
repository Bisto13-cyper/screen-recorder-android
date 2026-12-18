package com.bisto.screenrecorder.editor

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import com.bisto.screenrecorder.core.CrashLog
import java.nio.ByteBuffer
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * V3 "pro" editor operations, built on the same lossless sample-copy
 * pattern as [VideoEditor]: compressed samples are copied verbatim from a
 * [MediaExtractor] into a [MediaMuxer] (no decode/re-encode), originals are
 * never modified, and outputs are published through MediaStore as pending
 * entries first (Movies/ScreenRecorder, or Pictures/ScreenRecorder for GIF).
 *
 * Design / limits, per operation:
 *
 * - [splitCopy] keyframe caveat: without re-encoding, part 2 can only start
 *   at a sync (key) frame, so it begins at the sync sample at or *before*
 *   the requested split point and may overlap part 1 by up to one GOP
 *   (typically 1–2 s for screen recordings). Part 1 ends just before the
 *   split point. Frame-exact splitting would need a transcode pass.
 * - [mergeCopy] only concatenates files whose tracks are truly compatible
 *   (same track layout, codec mime, dimensions / sample-rate / channels,
 *   and identical codec-specific data — csd-0/1/2). The muxer carries one
 *   csd set (taken from the first file), so a second file with different
 *   SPS/PPS or AAC config is rejected with a clear message instead of
 *   producing a file whose second half will not decode. Merging arbitrary
 *   clips (different resolutions/codecs) would need re-encoding. The second
 *   file's timestamps are offset by the first file's duration.
 * - [speedCopy] is also a sample copy, with every presentation timestamp
 *   scaled by 1/speed. Players honor PTS, so video plays faster/slower
 *   with no quality loss and the export is near-instant. Audio samples are
 *   unchanged but scheduled at scaled PTS: the same PCM frames are played
 *   in less/more time, so pitch shifts up at 2x / down at 0.5x (no pitch
 *   correction — that would require decoding and time-stretching), and
 *   some players handle the squeezed/stretched audio track poorly.
 * - [exportGif] decodes frames with [MediaMetadataRetriever] at 10 fps,
 *   scales to at most 480 px wide, and encodes via [GifEncoder]. Duration
 *   is capped at 30 s / 300 frames to bound time and memory; bitmaps are
 *   recycled frame by frame.
 *
 * All functions are blocking — call them off the main thread. They never
 * throw: every failure is logged via [CrashLog.logError] and returned as
 * [Result.failure] with a readable message, and any half-written pending
 * MediaStore entry (including an already-finished split part) is deleted.
 */
object VideoEditorPro {

    /** Each split part must be at least this long. */
    const val MIN_SPLIT_PART_MS = 500L

    /** Speeds [speedCopy] accepts (exact values; anything else fails). */
    val SUPPORTED_SPEEDS: List<Float> = listOf(0.5f, 1.5f, 2.0f)

    const val GIF_FPS = 10
    const val GIF_DELAY_CS = 10 // 10 fps -> 10 centiseconds per frame
    const val GIF_MAX_WIDTH = 480
    const val GIF_MAX_DURATION_MS = 30_000L
    const val GIF_MAX_FRAMES = 300

    /** Codec signature of one track, for merge compatibility checks. */
    data class TrackSig(
        val mime: String,
        val width: Int,
        val height: Int,
        val sampleRate: Int,
        val channels: Int,
    )

    // ---- Pure helpers (unit-testable) ----

    /**
     * Null when a split at [atMs] in a recording of [durationMs] is usable,
     * otherwise why not. Both parts must be at least [MIN_SPLIT_PART_MS].
     */
    fun splitValidate(durationMs: Long, atMs: Long): String? = when {
        durationMs <= 0 -> "Could not read the recording's duration."
        durationMs < 2 * MIN_SPLIT_PART_MS ->
            "Recording is too short to split (needs at least " +
                "${2 * MIN_SPLIT_PART_MS} ms)."
        atMs < MIN_SPLIT_PART_MS ->
            "Split point is too close to the start " +
                "(part 1 must be at least ${MIN_SPLIT_PART_MS} ms)."
        atMs > durationMs - MIN_SPLIT_PART_MS ->
            "Split point is too close to the end " +
                "(part 2 must be at least ${MIN_SPLIT_PART_MS} ms)."
        else -> null
    }

    /**
     * Presentation timestamp scaled for playback at [speed]:
     * 2x halves it, 0.5x doubles it. Non-positive PTS clamp to 0; an
     * invalid speed (<= 0, NaN, infinite) leaves the PTS unchanged.
     */
    fun scaledPtsUs(ptsUs: Long, speed: Float): Long {
        if (ptsUs <= 0) return 0L
        if (speed <= 0f || speed.isNaN() || speed.isInfinite()) return ptsUs
        return (ptsUs.toDouble() / speed.toDouble()).roundToLong().coerceAtLeast(0L)
    }

    /** True when [speed] is one of [SUPPORTED_SPEEDS] (within float noise). */
    fun isSupportedSpeed(speed: Float): Boolean =
        SUPPORTED_SPEEDS.any { kotlin.math.abs(it - speed) < 0.001f }

    /**
     * Frame timestamps (ms) for a GIF starting at [startMs], covering
     * [durationMs] at [fps]: start, start + 1000/fps, ... while strictly
     * inside the window, capped at [GIF_MAX_FRAMES] frames. Empty when
     * [durationMs] or [fps] is not positive.
     */
    fun gifFrameTimes(startMs: Long, durationMs: Long, fps: Int): List<Long> {
        if (durationMs <= 0 || fps <= 0) return emptyList()
        val start = startMs.coerceAtLeast(0L)
        val times = mutableListOf<Long>()
        var index = 0
        while (times.size < GIF_MAX_FRAMES) {
            val offsetMs = (index * 1000.0 / fps).roundToLong()
            if (offsetMs >= durationMs) break
            val timeMs = start + offsetMs
            if (times.lastOrNull() != timeMs) times += timeMs
            index++
        }
        return times
    }

    /**
     * GIF dimensions for a [srcW]x[srcH] source capped at [maxW] wide,
     * aspect preserved, never upscaled. (0, 0) for invalid input.
     */
    fun gifSize(srcW: Int, srcH: Int, maxW: Int): Pair<Int, Int> {
        if (srcW <= 0 || srcH <= 0 || maxW <= 0) return 0 to 0
        if (srcW <= maxW) return srcW to srcH
        val height = (srcH.toDouble() * maxW / srcW).roundToInt().coerceAtLeast(1)
        return maxW to height
    }

    /**
     * Two tracks can be sample-copy merged only when codec and geometry /
     * audio parameters match exactly (mime compared case-insensitively).
     * Fields a track type does not use are 0 on both sides (audio has no
     * width/height, video has no sample rate/channels).
     */
    fun mergeCompatible(a: TrackSig, b: TrackSig): Boolean =
        a.mime.isNotBlank() &&
            a.mime.equals(b.mime, ignoreCase = true) &&
            a.width == b.width &&
            a.height == b.height &&
            a.sampleRate == b.sampleRate &&
            a.channels == b.channels

    // ---- Output names (pure) ----

    fun partName(displayName: String?, part: Int): String =
        "${VideoEditor.baseName(displayName)}_part$part.mp4"

    fun mergedName(displayName: String?): String =
        "${VideoEditor.baseName(displayName)}_merged.mp4"

    fun speedName(displayName: String?, speed: Float): String {
        val label = when {
            kotlin.math.abs(speed - 0.5f) < 0.001f -> "0.5"
            kotlin.math.abs(speed - 1.5f) < 0.001f -> "1.5"
            kotlin.math.abs(speed - 2.0f) < 0.001f -> "2.0"
            else -> speed.toString()
        }
        return "${VideoEditor.baseName(displayName)}_${label}x.mp4"
    }

    fun gifName(displayName: String?): String =
        "${VideoEditor.baseName(displayName)}_gif.gif"

    // ---- Operations (blocking, call off the main thread) ----

    /**
     * Split into "<base>_part1.mp4" ([0, atMs)) and "<base>_part2.mp4"
     * ([atMs, end)). Part 2 starts at the sync frame at/before [atMs]
     * (see class KDoc), so the parts may overlap by up to one GOP.
     * On any failure both parts are cleaned up.
     */
    fun splitCopy(
        context: Context,
        srcUri: Uri,
        atMs: Long,
        onProgress: (Float) -> Unit = {},
    ): Result<Pair<Uri, Uri>> {
        var part1: Uri? = null
        return try {
            val durationMs = probeDurationMs(context, srcUri)
                ?: return failure("splitCopy", "Could not read the recording's duration.")
            splitValidate(durationMs, atMs)?.let {
                return failure("splitCopy", it)
            }
            val displayName = displayName(context, srcUri)
            val atUs = atMs * 1000
            val durationUs = durationMs * 1000
            reportProgress(onProgress, 0f)

            val first = copyRange(
                context = context,
                srcUri = srcUri,
                startUs = 0,
                endUs = atUs - 1, // [0, at): exclude the sample at the split
                outputName = partName(displayName, 1),
                orientationHint = null,
                progressForSample = { sampleUs ->
                    0.5f * (sampleUs.toFloat() / atUs.coerceAtLeast(1))
                },
                onProgress = onProgress,
            )
            val part1Uri = first.getOrElse { return Result.failure(it) }
            part1 = part1Uri

            val second = copyRange(
                context = context,
                srcUri = srcUri,
                startUs = atUs,
                // Trailing slack: last sample PTS can sit past the
                // container duration metadata.
                endUs = durationUs + 2_000_000,
                outputName = partName(displayName, 2),
                orientationHint = null,
                progressForSample = { sampleUs ->
                    0.5f + 0.5f *
                        ((sampleUs - atUs).toFloat() /
                            (durationUs - atUs).coerceAtLeast(1))
                },
                onProgress = onProgress,
            )
            val part2 = second.getOrElse {
                // Cleanup: a lone part 1 would be a confusing half-result.
                part1?.let { uri -> deleteQuietly(context, uri) }
                return Result.failure(it)
            }
            reportProgress(onProgress, 1f)
            Result.success(part1Uri to part2)
        } catch (t: Throwable) {
            part1?.let { deleteQuietly(context, it) }
            failure("splitCopy", "Split failed: ${t.message ?: t.javaClass.simpleName}", t)
        }
    }

    /**
     * Concatenate [firstUri] + [secondUri] into "<base>_merged.mp4" by
     * sample copy. Fails (without writing anything) unless both files have
     * the same track layout with matching codecs/geometry/audio parameters
     * and identical csd; see the class KDoc.
     */
    fun mergeCopy(
        context: Context,
        firstUri: Uri,
        secondUri: Uri,
        onProgress: (Float) -> Unit = {},
    ): Result<Uri> {
        var firstExtractor: MediaExtractor? = null
        var secondExtractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var pfd: ParcelFileDescriptor? = null
        var pendingUri: Uri? = null
        var muxerStarted = false
        var completed = false
        return try {
            reportProgress(onProgress, 0f)
            val firstDurationMs = probeDurationMs(context, firstUri)
                ?: return failure("mergeCopy", "Could not read the first recording's duration.")
            val secondDurationMs = probeDurationMs(context, secondUri)
                ?: return failure("mergeCopy", "Could not read the second recording's duration.")
            val firstRotation = probeRotation(context, firstUri)
            if (probeRotation(context, secondUri) != firstRotation) {
                return failure(
                    "mergeCopy",
                    "Cannot merge: the recordings have different rotation metadata.",
                )
            }

            val firstEx = MediaExtractor().apply { setDataSource(context, firstUri, null) }
            firstExtractor = firstEx
            val secondEx = MediaExtractor().apply { setDataSource(context, secondUri, null) }
            secondExtractor = secondEx
            val firstTracks = selectedTracks(firstEx)
            val secondTracks = selectedTracks(secondEx)
            if (firstTracks.indices.isEmpty() || secondTracks.indices.isEmpty()) {
                return failure("mergeCopy", "One of the recordings has no audio or video track.")
            }

            // Pair tracks by kind (video with video, audio with audio, in
            // order) so a different track order in the file still merges.
            val pairs = pairTracks(firstEx, firstTracks.indices,
                secondEx, secondTracks.indices)
                ?: return failure(
                    "mergeCopy",
                    "Cannot merge: track layouts differ " +
                        "(${describeTracks(firstEx, firstTracks.indices)} vs " +
                        "${describeTracks(secondEx, secondTracks.indices)}). " +
                        "Merging needs matching codecs; re-encode one of them first.",
                )
            for ((firstIndex, secondIndex) in pairs) {
                val firstFormat = firstEx.getTrackFormat(firstIndex)
                val secondFormat = secondEx.getTrackFormat(secondIndex)
                val firstSig = trackSig(firstFormat)
                val secondSig = trackSig(secondFormat)
                if (!mergeCompatible(firstSig, secondSig)) {
                    return failure(
                        "mergeCopy",
                        "Cannot merge: track settings differ " +
                            "($firstSig vs $secondSig). Merging needs the same " +
                            "codec, resolution and audio settings; re-encode " +
                            "one of them first.",
                    )
                }
                if (!csdMatches(firstFormat, secondFormat)) {
                    return failure(
                        "mergeCopy",
                        "Cannot merge: codec configuration (csd) differs for " +
                            "${firstSig.mime}, so the second half would not " +
                            "decode. Re-encode one of them first.",
                    )
                }
            }
            firstTracks.indices.forEach { firstEx.selectTrack(it) }
            secondTracks.indices.forEach { secondEx.selectTrack(it) }

            val pending = insertPendingVideo(
                context, mergedName(displayName(context, firstUri)))
                ?: return failure("mergeCopy", "Could not create the output in Movies/ScreenRecorder.")
            pendingUri = pending
            val pfdLocal = context.contentResolver.openFileDescriptor(pending, "w")
                ?: return failure("mergeCopy", "Could not open the output file for writing.")
            pfd = pfdLocal
            val muxerLocal = MediaMuxer(
                pfdLocal.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = muxerLocal

            // Output tracks (and their csd) come from the first file; the
            // checks above guarantee the second file's samples fit them.
            val firstTrackMap = HashMap<Int, Int>()
            val secondTrackMap = HashMap<Int, Int>()
            for ((firstIndex, secondIndex) in pairs) {
                val muxerTrack = muxerLocal.addTrack(firstEx.getTrackFormat(firstIndex))
                firstTrackMap[firstIndex] = muxerTrack
                secondTrackMap[secondIndex] = muxerTrack
            }
            if (firstRotation != 0) muxerLocal.setOrientationHint(firstRotation)

            val maxInputSize = maxOf(firstTracks.maxInputSize, secondTracks.maxInputSize)
            val buffer = ByteBuffer.allocate(
                maxInputSize.coerceIn(64 * 1024, 16 * 1024 * 1024))
            val info = MediaCodec.BufferInfo()
            val lastWrittenUs = HashMap<Int, Long>()
            val firstDurationUs = firstDurationMs * 1000
            var lastReported = -1f
            fun report(value: Float) {
                val clamped = value.coerceIn(0f, 1f)
                if (clamped - lastReported >= 0.01f) {
                    lastReported = clamped
                    reportProgress(onProgress, clamped)
                }
            }

            muxerLocal.start()
            muxerStarted = true

            // First file: keep its timestamps (shifting up only if the
            // earliest sample is negative, which the muxer rejects).
            val firstBaseUs = minOf(0L, firstEx.sampleTime)
            val firstWritten = pumpSamples(
                extractor = firstEx,
                muxer = muxerLocal,
                trackMap = firstTrackMap,
                buffer = buffer,
                info = info,
                lastWrittenUs = lastWrittenUs,
                shouldStop = { false },
                accept = { true },
                ptsFor = { sampleUs -> sampleUs - firstBaseUs },
                onSampleTime = { sampleUs ->
                    report(0.5f * sampleUs.toFloat() / firstDurationUs.coerceAtLeast(1))
                },
            )
            if (firstWritten == 0) {
                return failure("mergeCopy", "No samples could be copied from the first recording.")
            }

            // Second file: offset by the first duration, but never so
            // little that its first sample would not be strictly after the
            // first file's last sample on the same track (duration metadata
            // can undershoot the final PTS).
            val secondBaseUs = secondEx.sampleTime.let { if (it < 0) 0L else it }
            val lastFirstUs = lastWrittenUs.values.maxOrNull() ?: -1L
            val offsetUs = maxOf(firstDurationUs, lastFirstUs + 1)
            val secondDurationUs = secondDurationMs * 1000
            val secondWritten = pumpSamples(
                extractor = secondEx,
                muxer = muxerLocal,
                trackMap = secondTrackMap,
                buffer = buffer,
                info = info,
                lastWrittenUs = lastWrittenUs,
                shouldStop = { false },
                accept = { true },
                ptsFor = { sampleUs -> offsetUs + (sampleUs - secondBaseUs) },
                onSampleTime = { sampleUs ->
                    report(
                        0.5f + 0.5f *
                            ((sampleUs - secondBaseUs).toFloat() /
                                secondDurationUs.coerceAtLeast(1)),
                    )
                },
            )
            if (secondWritten == 0) {
                return failure("mergeCopy", "No samples could be copied from the second recording.")
            }

            muxerLocal.stop()
            muxerStarted = false
            try { muxerLocal.release() } catch (_: Throwable) {}
            muxer = null
            try { pfdLocal.close() } catch (_: Throwable) {}
            pfd = null

            publish(context, pending, isImage = false)
            completed = true
            reportProgress(onProgress, 1f)
            Result.success(pending)
        } catch (t: Throwable) {
            failure("mergeCopy", "Merge failed: ${t.message ?: t.javaClass.simpleName}", t)
        } finally {
            if (muxerStarted) {
                try { muxer?.stop() } catch (_: Throwable) {}
            }
            try { muxer?.release() } catch (_: Throwable) {}
            try { pfd?.close() } catch (_: Throwable) {}
            try { firstExtractor?.release() } catch (_: Throwable) {}
            try { secondExtractor?.release() } catch (_: Throwable) {}
            if (!completed) pendingUri?.let { deleteQuietly(context, it) }
        }
    }

    /**
     * Copy the whole recording into "<base>_<speed>x.mp4" with timestamps
     * scaled by 1/[speed] (0.5, 1.5 or 2.0 only). No re-encode; see the
     * class KDoc for the audio pitch caveat.
     */
    fun speedCopy(
        context: Context,
        srcUri: Uri,
        speed: Float,
        onProgress: (Float) -> Unit = {},
    ): Result<Uri> = try {
        if (!isSupportedSpeed(speed)) {
            failure(
                "speedCopy",
                "Speed must be one of ${SUPPORTED_SPEEDS.joinToString(", ")}x.",
            )
        } else {
            val durationMs = probeDurationMs(context, srcUri)
                ?: return failure("speedCopy", "Could not read the recording's duration.")
            val durationUs = durationMs * 1000
            reportProgress(onProgress, 0f)
            val result = copyRange(
                context = context,
                srcUri = srcUri,
                startUs = 0,
                endUs = durationUs + 2_000_000,
                outputName = speedName(displayName(context, srcUri), speed),
                orientationHint = null,
                ptsTransform = { rebasedUs -> scaledPtsUs(rebasedUs, speed) },
                formatMutator = { format ->
                    // Keep the declared frame rate honest for players that
                    // read it; PTS remain authoritative. Sample rate must
                    // NOT change — the AAC frames are untouched.
                    val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (mime.startsWith("video/") &&
                        format.containsKey(MediaFormat.KEY_FRAME_RATE)
                    ) {
                        val rate = format.getInteger(MediaFormat.KEY_FRAME_RATE)
                        format.setInteger(
                            MediaFormat.KEY_FRAME_RATE,
                            (rate * speed).roundToInt().coerceAtLeast(1),
                        )
                    }
                },
                progressForSample = { sampleUs ->
                    sampleUs.toFloat() / durationUs.coerceAtLeast(1)
                },
                onProgress = onProgress,
            )
            if (result.isSuccess) reportProgress(onProgress, 1f)
            result
        }
    } catch (t: Throwable) {
        failure("speedCopy", "Speed change failed: ${t.message ?: t.javaClass.simpleName}", t)
    }

    /**
     * Export [durationMs] (capped at [GIF_MAX_DURATION_MS]) starting at
     * [startMs] as an animated GIF ("<base>_gif.gif", image/gif) in
     * Pictures/ScreenRecorder: [GIF_FPS] fps, at most [GIF_MAX_WIDTH] px
     * wide, at most [GIF_MAX_FRAMES] frames.
     */
    fun exportGif(
        context: Context,
        srcUri: Uri,
        startMs: Long,
        durationMs: Long,
        onProgress: (Float) -> Unit = {},
    ): Result<Uri> {
        var retriever: MediaMetadataRetriever? = null
        var pendingUri: Uri? = null
        var firstFrame: Bitmap? = null
        var completed = false
        return try {
            if (startMs < 0) {
                return failure("exportGif", "GIF start is before the beginning.")
            }
            if (durationMs <= 0) {
                return failure("exportGif", "GIF duration must be positive.")
            }
            val totalMs = probeDurationMs(context, srcUri)
                ?: return failure("exportGif", "Could not read the recording's duration.")
            if (startMs >= totalMs) {
                return failure("exportGif", "GIF start is past the end of the recording.")
            }
            val effectiveMs = minOf(durationMs, GIF_MAX_DURATION_MS, totalMs - startMs)
            val frameTimes = gifFrameTimes(startMs, effectiveMs, GIF_FPS)
            if (frameTimes.isEmpty()) {
                return failure("exportGif", "That GIF range contains no frames.")
            }
            reportProgress(onProgress, 0f)

            val retrieverLocal =
                MediaMetadataRetriever().apply { setDataSource(context, srcUri) }
            retriever = retrieverLocal
            // First frame at full size decides the GIF dimensions (this
            // also accounts for rotation metadata, unlike the container's
            // stored width/height).
            firstFrame = retrieverLocal.getFrameAtTime(
                frameTimes.first() * 1000,
                MediaMetadataRetriever.OPTION_CLOSEST,
            ) ?: return failure("exportGif", "No frame could be extracted at that position.")
            val firstBitmap = firstFrame
                ?: return failure("exportGif", "No frame could be extracted at that position.")
            val (gifW, gifH) = gifSize(firstBitmap.width, firstBitmap.height, GIF_MAX_WIDTH)
            if (gifW <= 0 || gifH <= 0) {
                return failure("exportGif", "Could not determine the recording's frame size.")
            }

            val encoder = GifEncoder(gifW, gifH, GIF_DELAY_CS)
            val pixels = IntArray(gifW * gifH)
            var framesWritten = 0
            for ((index, timeMs) in frameTimes.withIndex()) {
                val frame: Bitmap? = if (index == 0) {
                    val held = firstFrame
                    firstFrame = null
                    held
                } else {
                    // Scaled retrieval bounds memory; fall back to a full
                    // frame (scaled below) if it returns nothing.
                    retrieverLocal.getScaledFrameAtTime(
                        timeMs * 1000,
                        MediaMetadataRetriever.OPTION_CLOSEST,
                        gifW, gifH,
                    ) ?: retrieverLocal.getFrameAtTime(
                        timeMs * 1000,
                        MediaMetadataRetriever.OPTION_CLOSEST,
                    )
                }
                val currentFrame = frame
                if (currentFrame != null) {
                    var scaled: Bitmap? = null
                    try {
                        val toEncode =
                            if (currentFrame.width == gifW && currentFrame.height == gifH) {
                                currentFrame
                            } else {
                                Bitmap.createScaledBitmap(
                                    currentFrame, gifW, gifH, true,
                                ).also { scaled = it }
                            }
                        toEncode.getPixels(pixels, 0, gifW, 0, 0, gifW, gifH)
                        encoder.addFrame(pixels)
                        framesWritten++
                    } finally {
                        // Recycle promptly: at most two bitmaps are alive
                        // at once, however many frames the GIF has.
                        if (scaled != null && scaled !== currentFrame) scaled.recycle()
                        currentFrame.recycle()
                    }
                }
                reportProgress(
                    onProgress,
                    0.95f * (index + 1).toFloat() / frameTimes.size,
                )
            }
            if (framesWritten == 0) {
                return failure("exportGif", "No frames could be extracted for the GIF.")
            }
            val gifBytes = encoder.finish()
            if (gifBytes.isEmpty()) {
                return failure("exportGif", "GIF encoding produced no data.")
            }

            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME,
                    gifName(displayName(context, srcUri)))
                put(MediaStore.Images.Media.MIME_TYPE, "image/gif")
                put(MediaStore.Images.Media.RELATIVE_PATH, VideoEditor.IMAGE_RELATIVE_PATH)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val pending = context.contentResolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return failure("exportGif", "Could not create the GIF in Pictures/ScreenRecorder.")
            pendingUri = pending
            val written = context.contentResolver.openOutputStream(pending)?.use { out ->
                out.write(gifBytes)
                out.flush()
                true
            } ?: false
            if (!written) {
                return failure("exportGif", "Could not write the GIF file.")
            }
            publish(context, pending, isImage = true)
            completed = true
            reportProgress(onProgress, 1f)
            Result.success(pending)
        } catch (e: OutOfMemoryError) {
            failure(
                "exportGif",
                "Ran out of memory making the GIF; try a shorter range.",
                e,
            )
        } catch (t: Throwable) {
            failure("exportGif", "GIF export failed: ${t.message ?: t.javaClass.simpleName}", t)
        } finally {
            try { firstFrame?.recycle() } catch (_: Throwable) {}
            try { retriever?.release() } catch (_: Throwable) {}
            if (!completed) pendingUri?.let { deleteQuietly(context, it) }
        }
    }

    // ---- Sample-copy engine (duplicated from VideoEditor by design) ----

    private class TrackSelection(val indices: List<Int>, val maxInputSize: Int)

    /** Audio/video track indices of [extractor] plus the largest sample size. */
    private fun selectedTracks(extractor: MediaExtractor): TrackSelection {
        val selected = mutableListOf<Int>()
        var maxInputSize = 1024 * 1024
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                selected += i
                if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    maxInputSize = maxOf(
                        maxInputSize, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                }
            }
        }
        return TrackSelection(selected, maxInputSize)
    }

    private fun trackSig(format: MediaFormat): TrackSig = TrackSig(
        mime = format.getString(MediaFormat.KEY_MIME).orEmpty(),
        width = if (format.containsKey(MediaFormat.KEY_WIDTH)) {
            format.getInteger(MediaFormat.KEY_WIDTH)
        } else 0,
        height = if (format.containsKey(MediaFormat.KEY_HEIGHT)) {
            format.getInteger(MediaFormat.KEY_HEIGHT)
        } else 0,
        sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
            format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        } else 0,
        channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
            format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        } else 0,
    )

    private fun describeTracks(extractor: MediaExtractor, indices: List<Int>): String =
        indices.joinToString(", ") { trackSig(extractor.getTrackFormat(it)).mime }
            .ifBlank { "no tracks" }

    /**
     * Pair first/second track indices by kind in order, or null when the
     * per-kind counts differ.
     */
    private fun pairTracks(
        firstExtractor: MediaExtractor,
        firstIndices: List<Int>,
        secondExtractor: MediaExtractor,
        secondIndices: List<Int>,
    ): List<Pair<Int, Int>>? {
        fun byKind(extractor: MediaExtractor, indices: List<Int>) =
            indices.groupBy {
                extractor.getTrackFormat(it)
                    .getString(MediaFormat.KEY_MIME).orEmpty().substringBefore('/')
            }
        val firstByKind = byKind(firstExtractor, firstIndices)
        val secondByKind = byKind(secondExtractor, secondIndices)
        if (firstByKind.keys != secondByKind.keys) return null
        val pairs = mutableListOf<Pair<Int, Int>>()
        for ((kind, firstOfKind) in firstByKind) {
            val secondOfKind = secondByKind[kind] ?: return null
            if (firstOfKind.size != secondOfKind.size) return null
            pairs += firstOfKind.zip(secondOfKind)
        }
        return pairs
    }

    /** True when both formats carry byte-identical csd-0/1/2 (or none). */
    private fun csdMatches(a: MediaFormat, b: MediaFormat): Boolean {
        for (key in listOf("csd-0", "csd-1", "csd-2")) {
            if (!csdBytes(a, key).contentEquals(csdBytes(b, key))) return false
        }
        return true
    }

    private fun csdBytes(format: MediaFormat, key: String): ByteArray? {
        if (!format.containsKey(key)) return null
        val buffer = format.getByteBuffer(key) ?: return null
        val copy = buffer.duplicate()
        copy.rewind()
        val bytes = ByteArray(copy.remaining())
        copy.get(bytes)
        return bytes
    }

    /**
     * Copy samples with PTS in the rebased window into a new pending
     * Movies/ScreenRecorder entry and publish it. Mirrors
     * VideoEditor.copySamples: seek to the sync sample at/before
     * [startUs], rebase so it sits near zero, drop samples that would
     * break strictly-increasing per-track timestamps, delete the pending
     * entry on any failure.
     */
    private fun copyRange(
        context: Context,
        srcUri: Uri,
        startUs: Long,
        endUs: Long,
        outputName: String,
        orientationHint: Int?,
        ptsTransform: (Long) -> Long = { it },
        formatMutator: ((MediaFormat) -> Unit)? = null,
        progressForSample: (Long) -> Float,
        onProgress: (Float) -> Unit,
    ): Result<Uri> {
        var extractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var pfd: ParcelFileDescriptor? = null
        var pendingUri: Uri? = null
        var muxerStarted = false
        var completed = false
        return try {
            val extractorLocal =
                MediaExtractor().apply { setDataSource(context, srcUri, null) }
            extractor = extractorLocal
            val tracks = selectedTracks(extractorLocal)
            if (tracks.indices.isEmpty()) {
                return failure("copyRange", "The recording has no audio or video track to copy.")
            }
            tracks.indices.forEach { extractorLocal.selectTrack(it) }

            val pending = insertPendingVideo(context, outputName)
                ?: return failure("copyRange", "Could not create the output in Movies/ScreenRecorder.")
            pendingUri = pending
            val pfdLocal = context.contentResolver.openFileDescriptor(pending, "w")
                ?: return failure("copyRange", "Could not open the output file for writing.")
            pfd = pfdLocal
            val muxerLocal = MediaMuxer(
                pfdLocal.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = muxerLocal

            val trackMap = HashMap<Int, Int>()
            for (i in tracks.indices) {
                val format = extractorLocal.getTrackFormat(i)
                formatMutator?.invoke(format)
                trackMap[i] = muxerLocal.addTrack(format)
            }
            if (orientationHint != null) muxerLocal.setOrientationHint(orientationHint)

            if (startUs > 0) {
                // Land on the sync sample at/before the requested start;
                // copying from a non-sync frame would not decode.
                extractorLocal.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }
            val firstSampleUs = extractorLocal.sampleTime
            val offsetUs = when {
                firstSampleUs < 0 -> startUs
                startUs > 0 -> minOf(startUs, firstSampleUs)
                else -> minOf(0L, firstSampleUs)
            }

            muxerLocal.start()
            muxerStarted = true
            var lastReported = -1f
            val samplesWritten = pumpSamples(
                extractor = extractorLocal,
                muxer = muxerLocal,
                trackMap = trackMap,
                buffer = ByteBuffer.allocate(
                    tracks.maxInputSize.coerceIn(64 * 1024, 16 * 1024 * 1024)),
                info = MediaCodec.BufferInfo(),
                lastWrittenUs = HashMap(),
                // Samples are roughly chronological across tracks; allow
                // slack so a track running ahead does not cut off another
                // track still inside the range.
                shouldStop = { sampleUs -> sampleUs > endUs + 2_000_000 },
                accept = { sampleUs -> sampleUs in offsetUs..endUs },
                ptsFor = { sampleUs -> ptsTransform(sampleUs - offsetUs) },
                onSampleTime = { sampleUs ->
                    val progress = progressForSample(sampleUs).coerceIn(0f, 1f)
                    if (progress - lastReported >= 0.01f) {
                        lastReported = progress
                        reportProgress(onProgress, progress)
                    }
                },
            )
            if (samplesWritten == 0) {
                return failure("copyRange", "No samples fell inside that range; nothing was exported.")
            }
            muxerLocal.stop()
            muxerStarted = false
            try { muxerLocal.release() } catch (_: Throwable) {}
            muxer = null
            try { pfdLocal.close() } catch (_: Throwable) {}
            pfd = null

            publish(context, pending, isImage = false)
            completed = true
            Result.success(pending)
        } catch (t: Throwable) {
            failure("copyRange", "Export failed: ${t.message ?: t.javaClass.simpleName}", t)
        } finally {
            if (muxerStarted) {
                try { muxer?.stop() } catch (_: Throwable) {}
            }
            try { muxer?.release() } catch (_: Throwable) {}
            try { pfd?.close() } catch (_: Throwable) {}
            try { extractor?.release() } catch (_: Throwable) {}
            if (!completed) pendingUri?.let { deleteQuietly(context, it) }
        }
    }

    /**
     * Copy every remaining sample of [extractor] into [muxer] through
     * [trackMap], writing PTS from [ptsFor] and skipping samples rejected
     * by [accept] or that would break strictly-increasing per-track PTS.
     * Returns how many samples were written.
     */
    private fun pumpSamples(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        trackMap: Map<Int, Int>,
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo,
        lastWrittenUs: MutableMap<Int, Long>,
        shouldStop: (Long) -> Boolean,
        accept: (Long) -> Boolean,
        ptsFor: (Long) -> Long,
        onSampleTime: (Long) -> Unit,
    ): Int {
        var samplesWritten = 0
        while (true) {
            val sampleTimeUs = extractor.sampleTime
            if (sampleTimeUs < 0) break // end of stream
            if (shouldStop(sampleTimeUs)) break

            val muxerTrack = trackMap[extractor.sampleTrackIndex]
            if (muxerTrack != null && accept(sampleTimeUs)) {
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size > 0) {
                    val ptsUs = ptsFor(sampleTimeUs)
                    if (ptsUs > (lastWrittenUs[muxerTrack] ?: -1L)) {
                        info.offset = 0
                        info.size = size
                        info.presentationTimeUs = ptsUs
                        info.flags = if (
                            extractor.sampleFlags and
                                MediaExtractor.SAMPLE_FLAG_SYNC != 0
                        ) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        muxer.writeSampleData(muxerTrack, buffer, info)
                        lastWrittenUs[muxerTrack] = ptsUs
                        samplesWritten++
                    }
                }
            }
            onSampleTime(sampleTimeUs)
            if (!extractor.advance()) break
        }
        return samplesWritten
    }

    // ---- Probing / MediaStore helpers ----

    private fun insertPendingVideo(context: Context, outputName: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, outputName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, VideoEditor.VIDEO_RELATIVE_PATH)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        return context.contentResolver.insert(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
    }

    private fun probeDurationMs(context: Context, srcUri: Uri): Long? {
        var retriever: MediaMetadataRetriever? = null
        return try {
            val retrieverLocal =
                MediaMetadataRetriever().apply { setDataSource(context, srcUri) }
            retriever = retrieverLocal
            retrieverLocal.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.takeIf { it > 0 }
        } catch (_: Throwable) {
            null
        } finally {
            try { retriever?.release() } catch (_: Throwable) {}
        }
    }

    private fun probeRotation(context: Context, srcUri: Uri): Int {
        var retriever: MediaMetadataRetriever? = null
        return try {
            val retrieverLocal =
                MediaMetadataRetriever().apply { setDataSource(context, srcUri) }
            retriever = retrieverLocal
            retrieverLocal.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull()?.let { VideoEditor.normalizedRotation(it) } ?: 0
        } catch (_: Throwable) {
            0
        } finally {
            try { retriever?.release() } catch (_: Throwable) {}
        }
    }

    private fun displayName(context: Context, uri: Uri): String? = try {
        context.contentResolver.query(
            uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    } catch (_: Throwable) {
        null
    }

    private fun publish(context: Context, uri: Uri, isImage: Boolean) {
        val values = ContentValues().apply {
            if (isImage) {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            } else {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
        }
        context.contentResolver.update(uri, values, null, null)
    }

    private fun deleteQuietly(context: Context, uri: Uri) {
        try {
            context.contentResolver.delete(uri, null, null)
        } catch (_: Throwable) {
            // A leftover pending entry is invisible to other apps.
        }
    }

    private fun reportProgress(onProgress: (Float) -> Unit, value: Float) {
        try {
            onProgress(value.coerceIn(0f, 1f))
        } catch (_: Throwable) {
            // A broken progress callback must not fail the export.
        }
    }

    /** Log via [CrashLog] and wrap as [Result.failure]; never throws. */
    private fun <T> failure(where: String, message: String, cause: Throwable? = null): Result<T> {
        val error = IllegalStateException(message, cause)
        CrashLog.logError("VideoEditorPro.$where", error)
        return Result.failure(error)
    }
}
