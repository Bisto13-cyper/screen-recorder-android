package com.bisto.screenrecorder.editor

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.provider.MediaStore
import java.nio.ByteBuffer

/**
 * Lossless, no-re-encode editing: samples are copied verbatim from a
 * [MediaExtractor] into a [MediaMuxer], so exports are fast and quality is
 * identical to the original. The original recording is never modified;
 * every operation writes a new file and publishes it through MediaStore
 * (Movies/ScreenRecorder for video, Pictures/ScreenRecorder for frames).
 *
 * Keyframe limitation of trimming: without re-encoding, a video track can
 * only start at a sync (key) frame. [trimCopy] therefore starts the video
 * at the sync sample at or *before* the requested start, so the exported
 * clip may begin up to one GOP (typically 1–2 s for screen recordings)
 * earlier than requested. Audio is kept from that same point so A/V stay
 * in sync. The end is cut at the last sample at or before the requested
 * end. Frame-accurate trimming would require a decode/encode pass.
 *
 * All functions are blocking — call them off the main thread. They never
 * throw; failures come back as [Result.failure] with a readable message,
 * and any half-written pending MediaStore entry is deleted.
 */
object VideoEditor {

    const val MIN_TRIM_LENGTH_MS = 500L
    const val VIDEO_RELATIVE_PATH = "Movies/ScreenRecorder"
    const val IMAGE_RELATIVE_PATH = "Pictures/ScreenRecorder"

    /** A requested trim window. See [normalized]/[validate] for the rules. */
    data class TrimRange(val startMs: Long, val endMs: Long) {
        val lengthMs: Long get() = endMs - startMs

        /**
         * Clamp this range into `[0, durationMs]` and stretch/shift it so it
         * is at least [MIN_TRIM_LENGTH_MS] long. Returns null only when the
         * recording itself is shorter than the minimum. Pure/testable.
         */
        fun normalized(durationMs: Long): TrimRange? {
            if (durationMs < MIN_TRIM_LENGTH_MS) return null
            var start = startMs.coerceIn(0, durationMs)
            var end = endMs.coerceIn(0, durationMs)
            if (end < start) {
                val tmp = start; start = end; end = tmp
            }
            if (end - start < MIN_TRIM_LENGTH_MS) {
                end = minOf(durationMs, start + MIN_TRIM_LENGTH_MS)
                if (end - start < MIN_TRIM_LENGTH_MS) {
                    start = end - MIN_TRIM_LENGTH_MS
                }
            }
            return TrimRange(start, end)
        }

        /** Null when this range is usable as-is, otherwise why it is not. */
        fun validate(durationMs: Long): String? = when {
            durationMs < MIN_TRIM_LENGTH_MS ->
                "Recording is too short to trim (under ${MIN_TRIM_LENGTH_MS} ms)."
            startMs < 0 -> "Trim start is before the beginning."
            endMs > durationMs -> "Trim end is past the end of the recording."
            endMs <= startMs -> "Trim end must be after the start."
            lengthMs < MIN_TRIM_LENGTH_MS ->
                "Trimmed clip must be at least ${MIN_TRIM_LENGTH_MS} ms long."
            else -> null
        }
    }

    // ---- Pure helpers (unit-testable) ----

    /** 90/180/270 (also -90 etc.) normalized to 0..359, else null. */
    fun normalizedRotation(degrees: Int): Int? {
        val normalized = ((degrees % 360) + 360) % 360
        return if (normalized == 0 || normalized == 90 ||
            normalized == 180 || normalized == 270
        ) normalized else null
    }

    /** "Game.mp4" -> "Game"; "Game" -> "Game"; blank -> "recording". */
    fun baseName(displayName: String?): String {
        val name = displayName?.trim().orEmpty()
        val base = name.substringBeforeLast('.', name).trim()
        return base.ifBlank { "recording" }
    }

    fun trimmedName(displayName: String?): String = "${baseName(displayName)}_trim.mp4"

    fun rotatedName(displayName: String?, degrees: Int): String =
        "${baseName(displayName)}_rot${normalizedRotation(degrees) ?: degrees}.mp4"

    fun frameName(displayName: String?, atMs: Long): String =
        "${baseName(displayName)}_frame_${atMs.coerceAtLeast(0)}ms.png"

    // ---- Operations (blocking, call off the main thread) ----

    /**
     * Copy the samples in [range] into a new "<base>_trim.mp4".
     * [onProgress] receives 0f..1f on the calling thread.
     * See the class KDoc for the keyframe start caveat.
     */
    fun trimCopy(
        context: Context,
        srcUri: Uri,
        range: TrimRange,
        onProgress: (Float) -> Unit = {},
    ): Result<Uri> = try {
        val durationMs = probeDurationMs(context, srcUri)
            ?: return failure("Could not read the recording's duration.")
        val normalized = range.normalized(durationMs)
            ?: return failure(
                range.validate(durationMs) ?: "That trim range is not usable.")
        copySamples(
            context = context,
            srcUri = srcUri,
            startUs = normalized.startMs * 1000,
            endUs = normalized.endMs * 1000,
            orientationHint = null, // keep the source rotation metadata
            outputName = trimmedName(displayName(context, srcUri)),
            onProgress = onProgress,
        )
    } catch (t: Throwable) {
        failure("Trim failed: ${t.message ?: t.javaClass.simpleName}", t)
    }

    /**
     * Copy the whole recording into "<base>_rot<degrees>.mp4" with the
     * rotation metadata increased by [degrees] (90/180/270). This only
     * changes the orientation hint — pixels are not re-encoded, so players
     * that ignore rotation metadata will show the original orientation.
     */
    fun rotateCopy(
        context: Context,
        srcUri: Uri,
        degrees: Int,
        onProgress: (Float) -> Unit = {},
    ): Result<Uri> = try {
        val rotation = normalizedRotation(degrees)
        if (rotation == null || rotation == 0) {
            failure("Rotation must be 90, 180 or 270 degrees.")
        } else {
            val durationMs = probeDurationMs(context, srcUri)
                ?: return failure("Could not read the recording's duration.")
            val sourceRotation = probeRotation(context, srcUri)
            copySamples(
                context = context,
                srcUri = srcUri,
                startUs = 0,
                endUs = durationMs * 1000,
                orientationHint = (sourceRotation + rotation) % 360,
                outputName = rotatedName(displayName(context, srcUri), rotation),
                onProgress = onProgress,
            )
        }
    } catch (t: Throwable) {
        failure("Rotate failed: ${t.message ?: t.javaClass.simpleName}", t)
    }

    /**
     * Save the frame at [atMs] as a PNG in Pictures/ScreenRecorder.
     * Uses the closest frame (not just the closest keyframe), which can
     * take a moment on long recordings.
     */
    fun extractFrame(context: Context, srcUri: Uri, atMs: Long): Result<Uri> {
        var retriever: MediaMetadataRetriever? = null
        var pendingUri: Uri? = null
        return try {
            retriever = MediaMetadataRetriever().apply {
                setDataSource(context, srcUri)
            }
            val bitmap = retriever.getFrameAtTime(
                atMs.coerceAtLeast(0) * 1000,
                MediaMetadataRetriever.OPTION_CLOSEST,
            ) ?: return failure("No frame could be extracted at that position.")

            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME,
                    frameName(displayName(context, srcUri), atMs))
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, IMAGE_RELATIVE_PATH)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            pendingUri = context.contentResolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return failure("Could not create the image in Pictures/ScreenRecorder.")

            val written = context.contentResolver.openOutputStream(pendingUri)?.use { out ->
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
            } ?: false
            bitmap.recycle()
            if (!written) {
                deleteQuietly(context, pendingUri)
                return failure("Could not write the frame image.")
            }
            publish(context, pendingUri, isImage = true)
            Result.success(pendingUri)
        } catch (t: Throwable) {
            pendingUri?.let { deleteQuietly(context, it) }
            failure("Frame extraction failed: ${t.message ?: t.javaClass.simpleName}", t)
        } finally {
            try {
                retriever?.release()
            } catch (_: Throwable) {
                // Nothing useful to do if release itself fails.
            }
        }
    }

    // ---- Sample-copy engine ----

    private fun copySamples(
        context: Context,
        srcUri: Uri,
        startUs: Long,
        endUs: Long,
        orientationHint: Int?,
        outputName: String,
        onProgress: (Float) -> Unit,
    ): Result<Uri> {
        var extractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var pendingUri: Uri? = null
        var muxerStarted = false
        var completed = false
        try {
            reportProgress(onProgress, 0f)

            extractor = MediaExtractor().apply { setDataSource(context, srcUri, null) }

            // Select every audio/video track; map extractor index -> muxer
            // index once the output file exists.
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
            if (selected.isEmpty()) {
                return failure("The recording has no audio or video track to copy.")
            }
            selected.forEach { extractor.selectTrack(it) }

            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, outputName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, VIDEO_RELATIVE_PATH)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            pendingUri = context.contentResolver.insert(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: return failure("Could not create the output in Movies/ScreenRecorder.")

            val pfd = context.contentResolver.openFileDescriptor(pendingUri, "w")
                ?: return failure("Could not open the output file for writing.")
            // MediaMuxer takes ownership of writing; the descriptor must stay
            // open until the muxer is released, so close it in finally below.
            muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                val trackMap = HashMap<Int, Int>()
                for (i in selected) {
                    trackMap[i] = muxer.addTrack(extractor.getTrackFormat(i))
                }
                if (orientationHint != null) {
                    muxer.setOrientationHint(orientationHint)
                }

                if (startUs > 0) {
                    // Land on the sync sample at/before the requested start;
                    // copying from a non-sync frame would not decode.
                    extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                }
                // Rebase so the first kept sample sits at (or near) zero.
                // sampleTime here is the earliest pending sample, which for a
                // trim is the keyframe at/before startUs.
                val firstSampleUs = extractor.sampleTime
                val offsetUs = when {
                    firstSampleUs < 0 -> startUs
                    startUs > 0 -> minOf(startUs, firstSampleUs)
                    else -> minOf(0L, firstSampleUs)
                }

                muxer.start()
                muxerStarted = true

                val buffer = ByteBuffer.allocate(maxInputSize.coerceIn(64 * 1024, 16 * 1024 * 1024))
                val info = MediaCodec.BufferInfo()
                val lastWrittenUs = HashMap<Int, Long>()
                var samplesWritten = 0
                var lastReported = -1f
                val spanUs = (endUs - startUs).coerceAtLeast(1)

                while (true) {
                    val sampleTimeUs = extractor.sampleTime
                    if (sampleTimeUs < 0) break // end of stream
                    // Samples are roughly chronological across tracks; allow
                    // a little slack so a track running ahead does not cut
                    // off another track that is still inside the range.
                    if (sampleTimeUs > endUs + 2_000_000) break

                    val trackIndex = extractor.sampleTrackIndex
                    val muxerTrack = trackMap[trackIndex]
                    if (muxerTrack != null && sampleTimeUs in offsetUs..endUs) {
                        buffer.clear()
                        val size = extractor.readSampleData(buffer, 0)
                        if (size > 0) {
                            val rebasedUs = sampleTimeUs - offsetUs
                            // MediaMuxer needs strictly increasing timestamps
                            // per track; drop duplicates/out-of-order samples.
                            if (rebasedUs > (lastWrittenUs[muxerTrack] ?: -1L)) {
                                info.offset = 0
                                info.size = size
                                info.presentationTimeUs = rebasedUs
                                info.flags = if (
                                    extractor.sampleFlags and
                                        MediaExtractor.SAMPLE_FLAG_SYNC != 0
                                ) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                                muxer.writeSampleData(muxerTrack, buffer, info)
                                lastWrittenUs[muxerTrack] = rebasedUs
                                samplesWritten++
                            }
                        }
                    }

                    val progress = ((sampleTimeUs - startUs).toFloat() / spanUs)
                        .coerceIn(0f, 1f)
                    if (progress - lastReported >= 0.01f) {
                        lastReported = progress
                        reportProgress(onProgress, progress)
                    }
                    if (!extractor.advance()) break
                }

                if (samplesWritten == 0) {
                    return failure("No samples fell inside that range; nothing was exported.")
                }
                muxer.stop()
                muxerStarted = false
            } finally {
                // Release the muxer before closing its descriptor.
                try {
                    muxer?.release()
                } catch (_: Throwable) {
                }
                muxer = null
                muxerStarted = false
                try {
                    pfd.close()
                } catch (_: Throwable) {
                    // Descriptor close failure after a finished mux is benign.
                }
            }

            publish(context, pendingUri, isImage = false)
            completed = true
            reportProgress(onProgress, 1f)
            return Result.success(pendingUri)
        } catch (t: Throwable) {
            return failure("Export failed: ${t.message ?: t.javaClass.simpleName}", t)
        } finally {
            if (muxerStarted) {
                try {
                    muxer?.stop()
                } catch (_: Throwable) {
                    // Already failing; the pending entry is deleted above.
                }
            }
            try {
                muxer?.release()
            } catch (_: Throwable) {
            }
            try {
                extractor?.release()
            } catch (_: Throwable) {
            }
            // Any exit that did not publish (exception or early failure
            // return) removes the half-written pending entry.
            if (!completed) {
                pendingUri?.let { deleteQuietly(context, it) }
            }
        }
    }

    // ---- Probing / MediaStore helpers ----

    private fun probeDurationMs(context: Context, srcUri: Uri): Long? {
        var retriever: MediaMetadataRetriever? = null
        return try {
            retriever = MediaMetadataRetriever().apply { setDataSource(context, srcUri) }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.takeIf { it > 0 }
        } catch (_: Throwable) {
            null
        } finally {
            try {
                retriever?.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun probeRotation(context: Context, srcUri: Uri): Int {
        var retriever: MediaMetadataRetriever? = null
        return try {
            retriever = MediaMetadataRetriever().apply { setDataSource(context, srcUri) }
            retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull()?.let { normalizedRotation(it) } ?: 0
        } catch (_: Throwable) {
            0
        } finally {
            try {
                retriever?.release()
            } catch (_: Throwable) {
            }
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

    private fun failure(message: String, cause: Throwable? = null): Result<Uri> =
        Result.failure(if (cause != null) IllegalStateException(message, cause)
                       else IllegalStateException(message))
}
