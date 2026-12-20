package com.bisto.screenrecorder.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.bisto.screenrecorder.core.CrashLog
import java.io.File
import java.util.Locale
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max

/**
 * Timeline media for the editor (Recorder 1.5.0): the thumbnail strip and
 * the audio waveform. Both are extracted once, cached under `cacheDir`
 * keyed by recording name (+ timestamp / bucket count), and are purely
 * derived data — deleting the cache only costs a re-extract, and the
 * original recording is never modified. All extraction is blocking:
 * call off the main thread. Failures return empty/null rather than
 * throwing, so a recording without audio or with undecodable frames
 * simply shows no waveform / blank thumbs.
 */

/** One thumbnail slot: source time + cached JPEG (null = extraction failed). */
data class TimelineThumb(val timeMs: Long, val file: File?)

object TimelineThumbnails {

    const val DEFAULT_COUNT = 24
    private const val THUMB_WIDTH = 192
    private const val MAX_CACHED_FILES = 600

    /**
     * Evenly spaced thumbnail centre times for [durationMs]: the middle
     * of each of [count] equal slices, so the first/last thumbs are not
     * the (often black) very first/last frames. Pure/testable.
     */
    fun times(durationMs: Long, count: Int = DEFAULT_COUNT): List<Long> {
        if (durationMs <= 0 || count <= 0) return emptyList()
        return (0 until count).map { index ->
            ((index + 0.5) * durationMs / count).toLong()
                .coerceIn(0, durationMs)
        }
    }

    /** Cache file for one thumbnail, keyed by recording name + time. */
    fun cacheFile(context: Context, recordingName: String,
                  timeMs: Long): File {
        val key = DraftStore.sanitize(recordingName) +
            "_" + recordingName.hashCode().toUInt().toString(16)
        return File(
            File(context.cacheDir, "timeline-thumbs/$key"),
            "thumb_${timeMs.coerceAtLeast(0)}.jpg",
        )
    }

    /**
     * Load (extracting and caching what is missing) the thumbnail strip.
     * [onThumb] fires on the calling thread as each thumb becomes ready,
     * cached ones first-class, so the UI can fill the strip progressively.
     * Stops early when [isCancelled] turns true.
     */
    fun load(
        context: Context,
        uri: Uri,
        recordingName: String,
        durationMs: Long,
        count: Int = DEFAULT_COUNT,
        isCancelled: () -> Boolean = { false },
        onThumb: (TimelineThumb) -> Unit = {},
    ): List<TimelineThumb> {
        val wanted = times(durationMs, count)
        if (wanted.isEmpty()) return emptyList()
        val result = mutableListOf<TimelineThumb>()
        var retriever: MediaMetadataRetriever? = null
        try {
            for (timeMs in wanted) {
                if (cancelled(isCancelled)) break
                val file = cacheFile(context, recordingName, timeMs)
                val thumb = if (file.isFile && file.length() > 0) {
                    TimelineThumb(timeMs, file)
                } else {
                    val extracted = try {
                        if (retriever == null) {
                            retriever = MediaMetadataRetriever().apply {
                                setDataSource(context, uri)
                            }
                        }
                        extractOne(retriever!!, timeMs, file)
                    } catch (t: Throwable) {
                        CrashLog.logError("TimelineThumbnails.load", t)
                        false
                    }
                    TimelineThumb(timeMs, if (extracted) file else null)
                }
                result += thumb
                try { onThumb(thumb) } catch (_: Throwable) {}
            }
            pruneCache(context)
        } catch (t: Throwable) {
            CrashLog.logError("TimelineThumbnails.load", t)
        } finally {
            try { retriever?.release() } catch (_: Throwable) {}
        }
        return result
    }

    /** Decode a cached thumbnail for display; null when unreadable. */
    fun decode(file: File?): Bitmap? {
        if (file == null || !file.isFile) return null
        return try {
            BitmapFactory.decodeFile(file.absolutePath)
        } catch (_: Throwable) {
            null
        }
    }

    private fun extractOne(
        retriever: MediaMetadataRetriever,
        timeMs: Long,
        file: File,
    ): Boolean {
        // Closest sync frame: fast (no decode-from-keyframe walk) and
        // plenty accurate for a strip thumbnail.
        val frame = retriever.getFrameAtTime(
            timeMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            ?: return false
        try {
            val scaled = if (frame.width > THUMB_WIDTH) {
                val height = max(1,
                    frame.height * THUMB_WIDTH / frame.width)
                Bitmap.createScaledBitmap(frame, THUMB_WIDTH, height, true)
            } else frame
            try {
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, file.name + ".tmp")
                val written = tmp.outputStream().use { out ->
                    scaled.compress(Bitmap.CompressFormat.JPEG, 70, out)
                }
                if (!written) {
                    tmp.delete()
                    return false
                }
                if (!tmp.renameTo(file)) {
                    tmp.copyTo(file, overwrite = true)
                    tmp.delete()
                }
                return file.length() > 0
            } finally {
                if (scaled !== frame) scaled.recycle()
            }
        } finally {
            frame.recycle()
        }
    }

    /** Bound the cache: drop oldest thumbs beyond [MAX_CACHED_FILES]. */
    private fun pruneCache(context: Context) {
        try {
            val root = File(context.cacheDir, "timeline-thumbs")
            val files = root.walkTopDown()
                .filter { it.isFile && it.name.endsWith(".jpg") }
                .sortedBy { it.lastModified() }
                .toList()
            if (files.size > MAX_CACHED_FILES) {
                files.take(files.size - MAX_CACHED_FILES)
                    .forEach { it.delete() }
            }
        } catch (_: Throwable) {
            // Cache housekeeping must never fail the editor.
        }
    }

    private fun cancelled(isCancelled: () -> Boolean): Boolean = try {
        isCancelled()
    } catch (_: Throwable) {
        false
    }
}

/**
 * Pure waveform maths: peak bucketing + normalization, plus a streaming
 * accumulator the decoder feeds chunk by chunk. Peaks are max-absolute
 * sample values per bucket, normalized so the loudest bucket is 1.
 */
object WaveformMath {

    /** Peak per bucket for mono [samples] in -1..1. Pure/testable. */
    fun bucketPeaks(samples: FloatArray, buckets: Int): FloatArray {
        if (buckets <= 0) return FloatArray(0)
        val peaks = FloatArray(buckets)
        if (samples.isEmpty()) return peaks
        for (index in samples.indices) {
            val bucket = (index.toLong() * buckets / samples.size)
                .toInt().coerceIn(0, buckets - 1)
            val value = abs(samples[index]).coerceAtMost(1f)
            if (value > peaks[bucket]) peaks[bucket] = value
        }
        return peaks
    }

    /** Scale so the maximum peak is 1 (silence stays silence). */
    fun normalize(peaks: FloatArray): FloatArray {
        val maxPeak = peaks.maxOrNull() ?: 0f
        if (maxPeak <= 0f || maxPeak == 1f) return peaks.copyOf()
        return FloatArray(peaks.size) { peaks[it] / maxPeak }
    }
}

/**
 * Streaming peak accumulator: decoded PCM chunks arrive with their frame
 * offset, each frame's peak (max across channels) lands in its bucket.
 */
class WaveformAccumulator(
    val bucketCount: Int,
    private val totalFrames: Long,
) {
    private val peaks = FloatArray(bucketCount.coerceAtLeast(0))

    /** Add interleaved 16-bit PCM; [startFrame] is the chunk's first frame. */
    fun addPcm16(samples: ShortArray, sampleCount: Int, channels: Int,
                 startFrame: Long) {
        if (bucketCount <= 0 || totalFrames <= 0 || channels <= 0) return
        val frames = sampleCount / channels
        for (frame in 0 until frames) {
            var peak = 0f
            for (channel in 0 until channels) {
                val value = abs(
                    samples[frame * channels + channel].toInt()) / 32768f
                if (value > peak) peak = value
            }
            addPeak(startFrame + frame, peak)
        }
    }

    /** Add interleaved float PCM in -1..1. */
    fun addPcmFloat(samples: FloatArray, sampleCount: Int, channels: Int,
                    startFrame: Long) {
        if (bucketCount <= 0 || totalFrames <= 0 || channels <= 0) return
        val frames = sampleCount / channels
        for (frame in 0 until frames) {
            var peak = 0f
            for (channel in 0 until channels) {
                val value = abs(samples[frame * channels + channel])
                if (value > peak) peak = value
            }
            addPeak(startFrame + frame, peak.coerceAtMost(1f))
        }
    }

    private fun addPeak(frame: Long, peak: Float) {
        if (frame < 0) return
        val bucket = (frame * bucketCount / totalFrames)
            .toInt().coerceIn(0, bucketCount - 1)
        if (peak > peaks[bucket]) peaks[bucket] = peak
    }

    fun result(normalized: Boolean = true): FloatArray =
        if (normalized) WaveformMath.normalize(peaks) else peaks.copyOf()
}

/**
 * Decodes the (first) audio track — AAC for this app's recordings — with
 * [MediaCodec] and reduces it to [buckets] waveform peaks. Cached in
 * `cacheDir/waveforms/` keyed by recording name + bucket count.
 */
object AudioWaveform {

    const val DEFAULT_BUCKETS = 120
    private const val DEQUEUE_TIMEOUT_US = 10_000L
    private const val MAX_STALLS = 500

    fun cacheFile(context: Context, recordingName: String,
                  buckets: Int): File {
        val key = DraftStore.sanitize(recordingName) +
            "_" + recordingName.hashCode().toUInt().toString(16)
        return File(File(context.cacheDir, "waveforms"),
            "${key}_$buckets.txt")
    }

    /**
     * Peaks for [uri], from cache when present. Null when the recording
     * has no audio track or decoding fails (UI shows no waveform then).
     * Blocking; [onProgress] receives 0f..1f on the calling thread.
     */
    fun peaks(
        context: Context,
        uri: Uri,
        recordingName: String,
        durationMs: Long,
        buckets: Int = DEFAULT_BUCKETS,
        isCancelled: () -> Boolean = { false },
        onProgress: (Float) -> Unit = {},
    ): FloatArray? {
        if (buckets <= 0) return null
        readCache(context, recordingName, buckets)?.let { return it }
        val decoded = try {
            decodePeaks(context, uri, durationMs, buckets,
                isCancelled, onProgress)
        } catch (t: Throwable) {
            CrashLog.logError("AudioWaveform.peaks", t)
            null
        } ?: return null
        writeCache(context, recordingName, buckets, decoded)
        return decoded
    }

    /**
     * Cache text for [peaks]. Locale.US always: a comma-decimal locale
     * (e.g. German) would write "0,5000" and corrupt the comma-joined
     * format on read-back. Pure/testable.
     */
    fun encodePeaks(peaks: FloatArray): String =
        peaks.joinToString(",") { "%.4f".format(Locale.US, it) }

    /** Inverse of [encodePeaks]; null unless exactly [buckets] values. */
    fun decodePeaks(text: String, buckets: Int): FloatArray? {
        val values = text.split(',')
            .mapNotNull { it.trim().toFloatOrNull() }
        if (values.size != buckets) return null
        return FloatArray(buckets) {
            val v = values[it]
            if (v.isFinite()) v.coerceIn(0f, 1f) else 0f
        }
    }

    private fun readCache(context: Context, recordingName: String,
                          buckets: Int): FloatArray? = try {
        val file = cacheFile(context, recordingName, buckets)
        if (!file.isFile) null else decodePeaks(file.readText(), buckets)
    } catch (_: Throwable) {
        null
    }

    private fun writeCache(context: Context, recordingName: String,
                           buckets: Int, peaks: FloatArray) {
        try {
            val file = cacheFile(context, recordingName, buckets)
            file.parentFile?.mkdirs()
            file.writeText(encodePeaks(peaks))
        } catch (_: Throwable) {
            // Cache write failure only costs a re-decode next time.
        }
    }

    private fun decodePeaks(
        context: Context,
        uri: Uri,
        durationMs: Long,
        buckets: Int,
        isCancelled: () -> Boolean,
        onProgress: (Float) -> Unit,
    ): FloatArray? {
        var extractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        try {
            val ex = MediaExtractor().apply { setDataSource(context, uri, null) }
            extractor = ex
            var audioIndex = -1
            for (i in 0 until ex.trackCount) {
                val mime = ex.getTrackFormat(i)
                    .getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioIndex = i
                    break
                }
            }
            if (audioIndex < 0) return null
            val format = ex.getTrackFormat(audioIndex)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            var sampleRate = intOr(format, MediaFormat.KEY_SAMPLE_RATE, 48_000)
            var channels = intOr(format, MediaFormat.KEY_CHANNEL_COUNT, 2)
                .coerceIn(1, 8)
            val trackDurationUs = longOr(format, MediaFormat.KEY_DURATION, 0)
            val effectiveDurationMs = when {
                durationMs > 0 -> durationMs
                trackDurationUs > 0 -> trackDurationUs / 1000
                else -> return null
            }
            ex.selectTrack(audioIndex)

            val codec = MediaCodec.createDecoderByType(mime)
            decoder = codec
            codec.configure(format, null, null, 0)
            codec.start()

            var pcmEncoding = intOr(format, MediaFormat.KEY_PCM_ENCODING,
                android.media.AudioFormat.ENCODING_PCM_16BIT)
            val totalFrames = effectiveDurationMs * sampleRate / 1000
            val accumulator = WaveformAccumulator(buckets, totalFrames)
            var framesDecoded = 0L
            var inputDone = false
            var outputDone = false
            var stalls = 0
            var lastReported = -1f
            val info = MediaCodec.BufferInfo()

            while (!outputDone) {
                if (cancelled(isCancelled)) return null
                var progressed = false
                if (!inputDone) {
                    val inputIndex = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    if (inputIndex >= 0) {
                        progressed = true
                        val input = codec.getInputBuffer(inputIndex)
                        if (input == null) {
                            codec.queueInputBuffer(inputIndex, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            input.clear()
                            val size = ex.readSampleData(input, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(inputIndex, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inputIndex, 0, size,
                                    ex.sampleTime.coerceAtLeast(0), 0)
                                val progress = (ex.sampleTime / 1000f /
                                    effectiveDurationMs).coerceIn(0f, 1f)
                                if (progress - lastReported >= 0.05f) {
                                    lastReported = progress
                                    try { onProgress(progress) }
                                    catch (_: Throwable) {}
                                }
                                ex.advance()
                            }
                        }
                    }
                }
                val outputIndex = codec.dequeueOutputBuffer(
                    info, DEQUEUE_TIMEOUT_US)
                when {
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        progressed = true
                        val outFormat = codec.outputFormat
                        sampleRate = intOr(outFormat,
                            MediaFormat.KEY_SAMPLE_RATE, sampleRate)
                        channels = intOr(outFormat,
                            MediaFormat.KEY_CHANNEL_COUNT, channels)
                            .coerceIn(1, 8)
                        pcmEncoding = intOr(outFormat,
                            MediaFormat.KEY_PCM_ENCODING, pcmEncoding)
                    }
                    outputIndex >= 0 -> {
                        progressed = true
                        val isEos = info.flags and
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        if (info.size > 0) {
                            val buffer = codec.getOutputBuffer(outputIndex)
                            if (buffer != null) {
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)
                                framesDecoded += consumePcm(
                                    buffer, pcmEncoding, channels,
                                    accumulator, framesDecoded)
                            }
                        }
                        codec.releaseOutputBuffer(outputIndex, false)
                        if (isEos) outputDone = true
                    }
                }
                if (progressed) {
                    stalls = 0
                } else if (++stalls > MAX_STALLS) {
                    return null // wedged decoder: no waveform, no hang
                }
            }
            try { onProgress(1f) } catch (_: Throwable) {}
            return accumulator.result()
        } finally {
            try { decoder?.stop() } catch (_: Throwable) {}
            try { decoder?.release() } catch (_: Throwable) {}
            try { extractor?.release() } catch (_: Throwable) {}
        }
    }

    /** Feed one PCM chunk into [accumulator]; returns frames consumed. */
    private fun consumePcm(
        buffer: ByteBuffer,
        pcmEncoding: Int,
        channels: Int,
        accumulator: WaveformAccumulator,
        startFrame: Long,
    ): Long {
        val ordered = buffer.duplicate().order(ByteOrder.nativeOrder())
        return if (pcmEncoding == android.media.AudioFormat.ENCODING_PCM_FLOAT) {
            val floats = ordered.asFloatBuffer()
            val samples = FloatArray(floats.remaining())
            floats.get(samples)
            accumulator.addPcmFloat(samples, samples.size, channels, startFrame)
            (samples.size / channels.coerceAtLeast(1)).toLong()
        } else {
            // 16-bit is the decoder default; anything else is treated as
            // 16-bit rather than failing the whole waveform.
            val shorts = ordered.asShortBuffer()
            val samples = ShortArray(shorts.remaining())
            shorts.get(samples)
            accumulator.addPcm16(samples, samples.size, channels, startFrame)
            (samples.size / channels.coerceAtLeast(1)).toLong()
        }
    }

    private fun intOr(format: MediaFormat, key: String, fallback: Int): Int =
        try {
            if (format.containsKey(key)) format.getInteger(key) else fallback
        } catch (_: Throwable) {
            fallback
        }

    private fun longOr(format: MediaFormat, key: String, fallback: Long): Long =
        try {
            if (format.containsKey(key)) format.getLong(key) else fallback
        } catch (_: Throwable) {
            fallback
        }

    private fun cancelled(isCancelled: () -> Boolean): Boolean = try {
        isCancelled()
    } catch (_: Throwable) {
        false
    }
}
