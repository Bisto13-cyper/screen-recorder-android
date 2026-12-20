package com.bisto.screenrecorder.editor

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.provider.MediaStore
import com.bisto.screenrecorder.core.CrashLog
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Music / voiceover mixing for [Transcode.exportEdited] (Recorder 1.5.0).
 *
 * The edited video is first rendered (with its original audio) to a temp
 * file; [mix] then sample-copies that video track while decoding both
 * the original audio and the picked music/voiceover file, resampling
 * each to 48 kHz stereo (linear interpolation), applying the session
 * gains, and AAC-encoding the mix into the published MP4. The music
 * starts at the beginning and is trimmed to the video length (silence
 * after it ends — it does not loop, so a short voiceover never repeats).
 *
 * Limits: only the first audio track of each file is used; channels
 * beyond stereo are dropped (first two kept); resampling is linear, not
 * studio-grade; a recording with no audio track mixes music over
 * silence. Blocking — call off the main thread. Never throws: failures
 * delete the pending MediaStore entry and come back as [Result.failure],
 * so a failed mix never publishes a half-mixed file.
 */
object MusicMixer {

    private const val SAMPLE_RATE = 48_000
    private const val CHANNELS = 2
    private const val AAC_BITRATE = 160_000
    private const val CHUNK_FRAMES = 1024
    private const val DEQUEUE_TIMEOUT_US = 10_000L

    fun mix(
        context: Context,
        videoFile: File,
        musicUri: Uri,
        musicVolume: Float,
        originalVolume: Float,
        outName: String,
        onProgress: (Float) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): Result<Uri> {
        var videoExtractor: MediaExtractor? = null
        var originalSource: PcmSource? = null
        var musicSource: PcmSource? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var pendingUri: Uri? = null
        var muxerStarted = false
        var completed = false
        var pfd: android.os.ParcelFileDescriptor? = null
        return try {
            reportProgress(onProgress, 0f)
            if (cancelled(isCancelled)) {
                return failure("Music mix cancelled.")
            }
            if (!videoFile.isFile || videoFile.length() == 0L) {
                return failure("Rendered video for mixing is missing.")
            }

            // --- Probe the rendered video file ---
            val videoEx = MediaExtractor().apply {
                setDataSource(videoFile.absolutePath)
            }
            videoExtractor = videoEx
            var videoIndex = -1
            var videoMaxInput = 1024 * 1024
            var durationUs = 0L
            for (i in 0 until videoEx.trackCount) {
                val format = videoEx.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") && videoIndex < 0) {
                    videoIndex = i
                    if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        videoMaxInput = maxOf(videoMaxInput,
                            format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                    }
                    if (format.containsKey(MediaFormat.KEY_DURATION)) {
                        durationUs = maxOf(durationUs,
                            format.getLong(MediaFormat.KEY_DURATION))
                    }
                }
            }
            if (videoIndex < 0) {
                return failure("Rendered video has no video track to mix into.")
            }
            if (durationUs <= 0) {
                return failure("Could not read the rendered video's duration.")
            }
            videoEx.selectTrack(videoIndex)
            val videoFormat = videoEx.getTrackFormat(videoIndex)

            // --- Open both audio sources (original may be silent) ---
            originalSource = PcmSource.openFile(videoFile)
            musicSource = PcmSource.openUri(context, musicUri)
                ?: return failure(
                    "Could not decode the picked audio file. " +
                        "Pick an MP3/M4A/AAC/OGG file and try again.")
            val original = originalSource?.let { ResampledSource(it) }
            val music = ResampledSource(musicSource)
            val musicGain = sanitizeGain(musicVolume, 0.5f)
            val originalGain = sanitizeGain(originalVolume, 1f)

            // --- Output: pending MediaStore entry + AAC encoder ---
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, outName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH,
                    VideoEditor.VIDEO_RELATIVE_PATH)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val pending = context.contentResolver.insert(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: return failure(
                    "Could not create the output in Movies/ScreenRecorder.")
            pendingUri = pending
            val pfdLocal = context.contentResolver
                .openFileDescriptor(pending, "w")
                ?: return failure("Could not open the output file for writing.")
            pfd = pfdLocal
            val muxerLocal = MediaMuxer(
                pfdLocal.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = muxerLocal
            muxerLocal.setOrientationHint(0) // rotation baked in pass 1
            val videoMuxTrack = muxerLocal.addTrack(videoFormat)

            val encoderLocal = MediaCodec.createEncoderByType(
                MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder = encoderLocal
            val encoderFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, AAC_BITRATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
            }
            encoderLocal.configure(
                encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoderLocal.start()

            var audioMuxTrack = -1
            var encoderDone = false
            var lastVideoPtsUs = -1L
            var lastAudioPtsUs = -1L
            var videoDone = false
            val videoBuffer = ByteBuffer.allocate(
                videoMaxInput.coerceIn(64 * 1024, 16 * 1024 * 1024))
            val videoInfo = MediaCodec.BufferInfo()

            /** Copy video samples with PTS <= [upToUs] into the muxer. */
            fun writeVideoUpTo(upToUs: Long) {
                if (!muxerStarted || videoDone) return
                while (true) {
                    val sampleUs = videoEx.sampleTime
                    if (sampleUs < 0) {
                        videoDone = true
                        return
                    }
                    if (sampleUs > upToUs) return
                    videoBuffer.clear()
                    val size = videoEx.readSampleData(videoBuffer, 0)
                    if (size > 0 && sampleUs > lastVideoPtsUs) {
                        videoInfo.offset = 0
                        videoInfo.size = size
                        videoInfo.presentationTimeUs = sampleUs
                        videoInfo.flags = if (
                            videoEx.sampleFlags and
                                MediaExtractor.SAMPLE_FLAG_SYNC != 0
                        ) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        muxerLocal.writeSampleData(
                            videoMuxTrack, videoBuffer, videoInfo)
                        lastVideoPtsUs = sampleUs
                    }
                    if (!videoEx.advance()) {
                        videoDone = true
                        return
                    }
                }
            }

            /** Drain AAC output; starts the muxer on format change. */
            fun drainEncoder(timeoutUs: Long) {
                var waitUs = timeoutUs
                val info = MediaCodec.BufferInfo()
                while (!encoderDone) {
                    val index = encoderLocal.dequeueOutputBuffer(info, waitUs)
                    waitUs = 0
                    when {
                        index == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            check(!muxerStarted) {
                                "AAC encoder format changed twice."
                            }
                            audioMuxTrack =
                                muxerLocal.addTrack(encoderLocal.outputFormat)
                            muxerLocal.start()
                            muxerStarted = true
                        }
                        index >= 0 -> {
                            val isEos = info.flags and
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            val isConfig = info.flags and
                                MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                            if (info.size > 0 && !isConfig) {
                                check(muxerStarted) {
                                    "AAC data before encoder format."
                                }
                                // Keep the file roughly interleaved.
                                writeVideoUpTo(info.presentationTimeUs + 500_000)
                                val buffer = encoderLocal
                                    .getOutputBuffer(index)
                                    ?: throw IllegalStateException(
                                        "AAC output buffer was null.")
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)
                                if (info.presentationTimeUs <= lastAudioPtsUs) {
                                    info.presentationTimeUs = lastAudioPtsUs + 1
                                }
                                muxerLocal.writeSampleData(
                                    audioMuxTrack, buffer, info)
                                lastAudioPtsUs = info.presentationTimeUs
                            }
                            encoderLocal.releaseOutputBuffer(index, false)
                            if (isEos) encoderDone = true
                        }
                        else -> return
                    }
                }
            }

            // --- Mix loop: 1024-frame chunks at 48 kHz stereo ---
            val totalFrames = durationUs * SAMPLE_RATE / 1_000_000
            var framesMixed = 0L
            var lastReported = -1f
            val originalChunk = FloatArray(CHUNK_FRAMES * CHANNELS)
            val musicChunk = FloatArray(CHUNK_FRAMES * CHANNELS)
            while (framesMixed < totalFrames) {
                if (cancelled(isCancelled)) {
                    return failure("Music mix cancelled.")
                }
                val frames = minOf(
                    CHUNK_FRAMES.toLong(), totalFrames - framesMixed).toInt()
                original?.read(originalChunk, frames)
                    ?: originalChunk.fill(0f)
                music.read(musicChunk, frames)

                // Queue the mixed PCM into the AAC encoder, draining as
                // needed so its input queue cannot deadlock us.
                var queued = false
                var stalls = 0
                while (!queued) {
                    drainEncoder(0)
                    val inputIndex = encoderLocal.dequeueInputBuffer(
                        DEQUEUE_TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val input = encoderLocal.getInputBuffer(inputIndex)
                            ?: throw IllegalStateException(
                                "AAC input buffer was null.")
                        input.clear()
                        input.order(ByteOrder.LITTLE_ENDIAN)
                        for (frame in 0 until frames) {
                            for (channel in 0 until CHANNELS) {
                                val index = frame * CHANNELS + channel
                                val mixed = originalChunk[index] *
                                    originalGain +
                                    musicChunk[index] * musicGain
                                // NaN (corrupt float PCM) must become
                                // silence: roundToInt() throws on NaN.
                                val clamped = if (mixed.isFinite()) {
                                    mixed.coerceIn(-1f, 1f)
                                } else 0f
                                input.putShort(
                                    (clamped * 32767f).roundToInt()
                                        .coerceIn(-32768, 32767).toShort())
                            }
                        }
                        val ptsUs = framesMixed * 1_000_000 / SAMPLE_RATE
                        encoderLocal.queueInputBuffer(
                            inputIndex, 0, frames * CHANNELS * 2, ptsUs, 0)
                        queued = true
                    } else if (++stalls > 500) {
                        throw IllegalStateException(
                            "AAC encoder stopped accepting input.")
                    }
                }
                framesMixed += frames
                val progress = (framesMixed.toFloat() /
                    totalFrames.coerceAtLeast(1)).coerceIn(0f, 1f)
                if (progress - lastReported >= 0.01f) {
                    lastReported = progress
                    reportProgress(onProgress, progress)
                }
            }

            // Flush the encoder, then any video past the last audio.
            var eosQueued = false
            var stalls = 0
            while (!encoderDone) {
                if (cancelled(isCancelled)) {
                    return failure("Music mix cancelled.")
                }
                if (!eosQueued) {
                    val inputIndex = encoderLocal.dequeueInputBuffer(
                        DEQUEUE_TIMEOUT_US)
                    if (inputIndex >= 0) {
                        encoderLocal.queueInputBuffer(
                            inputIndex, 0, 0,
                            framesMixed * 1_000_000 / SAMPLE_RATE,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosQueued = true
                    }
                }
                drainEncoder(DEQUEUE_TIMEOUT_US)
                if (!encoderDone && ++stalls > 1000) {
                    throw IllegalStateException(
                        "AAC encoder did not finish.")
                }
            }
            writeVideoUpTo(Long.MAX_VALUE)
            if (lastVideoPtsUs < 0) {
                return failure("No video samples could be copied for mixing.")
            }
            muxerLocal.stop()
            muxerStarted = false
            try { pfd?.close() } catch (_: Throwable) {}
            pfd = null

            val publishValues = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            context.contentResolver.update(pending, publishValues, null, null)
            completed = true
            reportProgress(onProgress, 1f)
            Result.success(pending)
        } catch (t: Throwable) {
            CrashLog.logError("MusicMixer.mix", t)
            Result.failure(IllegalStateException(
                "Music mix failed: ${t.message ?: t.javaClass.simpleName}", t))
        } finally {
            try { encoder?.stop() } catch (_: Throwable) {}
            try { encoder?.release() } catch (_: Throwable) {}
            if (muxerStarted) {
                try { muxer?.stop() } catch (_: Throwable) {}
            }
            try { muxer?.release() } catch (_: Throwable) {}
            try { pfd?.close() } catch (_: Throwable) {}
            try { originalSource?.release() } catch (_: Throwable) {}
            try { musicSource?.release() } catch (_: Throwable) {}
            try { videoExtractor?.release() } catch (_: Throwable) {}
            if (!completed) {
                pendingUri?.let {
                    try {
                        context.contentResolver.delete(it, null, null)
                    } catch (_: Throwable) {}
                }
            }
        }
    }

    private fun sanitizeGain(value: Float, fallback: Float): Float =
        if (value.isFinite()) value.coerceIn(0f, 1.5f) else fallback

    private fun reportProgress(onProgress: (Float) -> Unit, value: Float) {
        try {
            onProgress(value.coerceIn(0f, 1f))
        } catch (_: Throwable) {
        }
    }

    private fun cancelled(isCancelled: () -> Boolean): Boolean = try {
        isCancelled()
    } catch (_: Throwable) {
        false
    }

    private fun failure(message: String): Result<Uri> =
        Result.failure(IllegalStateException(message))
}

/**
 * One decodable audio track as stereo float frames at its native sample
 * rate. Decoded chunks queue up; [nextFrame] pumps the codec on demand.
 * Returns null at end of stream (or if the decoder wedges).
 */
private class PcmSource private constructor(
    private val extractor: MediaExtractor,
    private val decoder: MediaCodec,
    initialFormat: MediaFormat,
) {
    var sampleRate: Int = intOr(initialFormat,
        MediaFormat.KEY_SAMPLE_RATE, 48_000).coerceIn(8_000, 192_000)
        private set
    private var channels: Int = intOr(initialFormat,
        MediaFormat.KEY_CHANNEL_COUNT, 2).coerceIn(1, 8)
    private var pcmEncoding: Int = intOr(initialFormat,
        MediaFormat.KEY_PCM_ENCODING, android.media.AudioFormat.ENCODING_PCM_16BIT)

    private val chunks = ArrayDeque<FloatArray>()
    private var chunkFrameOffset = 0
    private var inputDone = false
    private var outputDone = false
    private var stalls = 0

    /** Next stereo frame (L, R) in -1..1, or null at end of stream. */
    fun nextFrame(): FloatArray? {
        while (true) {
            val chunk = chunks.firstOrNull()
            if (chunk != null) {
                val base = chunkFrameOffset * 2
                if (base + 1 < chunk.size) {
                    chunkFrameOffset++
                    return floatArrayOf(chunk[base], chunk[base + 1])
                }
                chunks.removeFirst()
                chunkFrameOffset = 0
                continue
            }
            if (outputDone) return null
            if (!pump()) {
                if (++stalls > 1000) return null
            } else {
                stalls = 0
            }
        }
    }

    /** Feed one input / drain one output. True when anything moved. */
    private fun pump(): Boolean {
        var progressed = false
        if (!inputDone) {
            val inputIndex = decoder.dequeueInputBuffer(5_000)
            if (inputIndex >= 0) {
                progressed = true
                val input = decoder.getInputBuffer(inputIndex)
                if (input == null) {
                    decoder.queueInputBuffer(inputIndex, 0, 0, 0,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputDone = true
                } else {
                    input.clear()
                    val size = extractor.readSampleData(input, 0)
                    if (size < 0) {
                        decoder.queueInputBuffer(inputIndex, 0, 0, 0,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        decoder.queueInputBuffer(inputIndex, 0, size,
                            extractor.sampleTime.coerceAtLeast(0), 0)
                        extractor.advance()
                    }
                }
            }
        }
        val info = MediaCodec.BufferInfo()
        val outputIndex = decoder.dequeueOutputBuffer(info, 5_000)
        when {
            outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                progressed = true
                val format = decoder.outputFormat
                sampleRate = intOr(format, MediaFormat.KEY_SAMPLE_RATE,
                    sampleRate).coerceIn(8_000, 192_000)
                channels = intOr(format, MediaFormat.KEY_CHANNEL_COUNT,
                    channels).coerceIn(1, 8)
                pcmEncoding = intOr(format, MediaFormat.KEY_PCM_ENCODING,
                    pcmEncoding)
            }
            outputIndex >= 0 -> {
                progressed = true
                val isEos = info.flags and
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                if (info.size > 0) {
                    decoder.getOutputBuffer(outputIndex)?.let { buffer ->
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        toStereo(buffer)?.let { chunks.addLast(it) }
                    }
                }
                decoder.releaseOutputBuffer(outputIndex, false)
                if (isEos) outputDone = true
            }
        }
        return progressed
    }

    /** Convert one PCM chunk to interleaved stereo float frames. */
    private fun toStereo(buffer: ByteBuffer): FloatArray? {
        val ordered = buffer.duplicate().order(ByteOrder.nativeOrder())
        val channelCount = channels.coerceAtLeast(1)
        return if (pcmEncoding == android.media.AudioFormat.ENCODING_PCM_FLOAT) {
            val floats = ordered.asFloatBuffer()
            val samples = FloatArray(floats.remaining())
            floats.get(samples)
            val frames = samples.size / channelCount
            if (frames == 0) null else FloatArray(frames * 2) { index ->
                val frame = index / 2
                val channel = if (channelCount == 1) 0 else index % 2
                val sample = samples[frame * channelCount + channel]
                if (sample.isFinite()) sample.coerceIn(-1f, 1f) else 0f
            }
        } else {
            val shorts = ordered.asShortBuffer()
            val samples = ShortArray(shorts.remaining())
            shorts.get(samples)
            val frames = samples.size / channelCount
            if (frames == 0) null else FloatArray(frames * 2) { index ->
                val frame = index / 2
                val channel = if (channelCount == 1) 0 else index % 2
                samples[frame * channelCount + channel] / 32768f
            }
        }
    }

    fun release() {
        try { decoder.stop() } catch (_: Throwable) {}
        try { decoder.release() } catch (_: Throwable) {}
        try { extractor.release() } catch (_: Throwable) {}
    }

    companion object {
        fun openUri(context: Context, uri: Uri): PcmSource? {
            val extractor = MediaExtractor()
            return try {
                extractor.setDataSource(context, uri, null)
                open(extractor)
            } catch (t: Throwable) {
                // open() releases on its own failures; a setDataSource
                // failure lands here with the extractor still ours.
                try { extractor.release() } catch (_: Throwable) {}
                CrashLog.logError("MusicMixer.openUri", t)
                null
            }
        }

        fun openFile(file: File): PcmSource? {
            val extractor = MediaExtractor()
            return try {
                extractor.setDataSource(file.absolutePath)
                open(extractor)
            } catch (t: Throwable) {
                try { extractor.release() } catch (_: Throwable) {}
                CrashLog.logError("MusicMixer.openFile", t)
                null
            }
        }

        /**
         * Takes ownership of [extractor]: on success the returned
         * source owns it (and the decoder); on any failure both are
         * released here, never leaked.
         */
        private fun open(extractor: MediaExtractor): PcmSource? {
            var decoder: MediaCodec? = null
            return try {
                var audioIndex = -1
                for (i in 0 until extractor.trackCount) {
                    val mime = extractor.getTrackFormat(i)
                        .getString(MediaFormat.KEY_MIME).orEmpty()
                    if (mime.startsWith("audio/")) {
                        audioIndex = i
                        break
                    }
                }
                if (audioIndex < 0) {
                    extractor.release()
                    return null
                }
                val format = extractor.getTrackFormat(audioIndex)
                val mime = format.getString(MediaFormat.KEY_MIME)
                if (mime == null) {
                    extractor.release()
                    return null
                }
                extractor.selectTrack(audioIndex)
                val codec = MediaCodec.createDecoderByType(mime)
                decoder = codec
                codec.configure(format, null, null, 0)
                codec.start()
                PcmSource(extractor, codec, format)
            } catch (t: Throwable) {
                try { decoder?.stop() } catch (_: Throwable) {}
                try { decoder?.release() } catch (_: Throwable) {}
                try { extractor.release() } catch (_: Throwable) {}
                CrashLog.logError("MusicMixer.open", t)
                null
            }
        }

        private fun intOr(format: MediaFormat, key: String,
                          fallback: Int): Int = try {
            if (format.containsKey(key)) format.getInteger(key) else fallback
        } catch (_: Throwable) {
            fallback
        }
    }
}

/**
 * Linear-interpolation resampler from a [PcmSource]'s native rate to
 * 48 kHz stereo. [read] always fills exactly [frames] frames, padding
 * with silence after the source ends.
 */
private class ResampledSource(private val source: PcmSource) {
    private var frameA: FloatArray? = null
    private var frameB: FloatArray? = null
    private var phase = 0.0
    private var exhausted = false

    fun read(out: FloatArray, frames: Int) {
        if (frameA == null && !exhausted) {
            frameA = source.nextFrame()
            frameB = source.nextFrame()
            if (frameA == null) exhausted = true
        }
        val step = source.sampleRate.toDouble() / 48_000.0
        for (frame in 0 until frames) {
            val a = frameA
            val b = frameB
            if (a == null) {
                out[frame * 2] = 0f
                out[frame * 2 + 1] = 0f
                continue
            }
            val t = phase.toFloat()
            out[frame * 2] = a[0] + ((b?.get(0) ?: a[0]) - a[0]) * t
            out[frame * 2 + 1] = a[1] + ((b?.get(1) ?: a[1]) - a[1]) * t
            phase += step
            while (phase >= 1.0) {
                phase -= 1.0
                frameA = frameB
                frameB = if (frameA == null) null else source.nextFrame()
                if (frameA == null) {
                    exhausted = true
                    break
                }
            }
        }
    }
}
