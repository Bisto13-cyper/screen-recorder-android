package com.bisto.screenrecorder.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.media.projection.MediaProjection
import android.os.Bundle
import android.util.Log
import android.view.Surface
import com.bisto.screenrecorder.NativeCore
import com.bisto.screenrecorder.core.AudioSource
import com.bisto.screenrecorder.core.RecordingSettings
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Video + PCM-audio pipeline used when internal (playback-capture) audio is
 * involved, because MediaRecorder cannot consume an AudioRecord stream.
 *
 *   VirtualDisplay ──► H.264 MediaCodec (input Surface) ──┐
 *                                                          ├─► MediaMuxer (MP4)
 *   mic AudioRecord ──┐                                    │
 *                     ├─► NativeCore.mixPcm (Rust) ─► AAC MediaCodec ─┘
 *   playback-capture ─┘    (Kotlin fallback if .so missing)
 *   AudioRecord
 *
 * Audio is captured as 44.1 kHz PCM16, normalised to stereo (mono sources
 * are duplicated), mixed with per-source gains, then AAC-LC encoded.
 * Pause drops encoded samples and offsets timestamps so the output has no
 * gap; a sync frame is requested on resume.
 *
 * Consent: playback capture is bound to the user's MediaProjection token
 * (AudioPlaybackCaptureConfiguration), so internal audio only flows while
 * the user-approved projection is alive. Apps that opt out of capture
 * (allowAudioPlaybackCapture=false / DRM) simply contribute silence.
 */
class PcmMuxerPipeline(
    private val settings: RecordingSettings,
    private val projection: MediaProjection,
    private val width: Int,
    private val height: Int,
    private val videoBitrate: Int,
    private val outputFd: FileDescriptor,
    private val onError: (String) -> Unit,
    /** V4: mixed-audio RMS (0..1) about every 0.5 s, for chapters. */
    private val onEnergy: ((Float) -> Unit)? = null,
) {
    companion object {
        private const val TAG = "PcmMuxerPipeline"
        private const val CHANNELS = 2 // internal mixing is always stereo
        private const val CHUNK_FRAMES = 1024
    }

    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var micRecord: AudioRecord? = null
    private var internalRecord: AudioRecord? = null
    private val sampleRate: Int = settings.audioSampleRate
    private val outChannels: Int = settings.audioChannels.coerceIn(1, 2)
    private var noiseSuppressor: NoiseSuppressor? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var micChannels = 1
    private var internalChannels = 2

    /** Surface the VirtualDisplay renders into. Valid after [prepare]. */
    var inputSurface: Surface? = null
        private set

    private val running = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    @Volatile private var stopRequested = false

    private var energyCounter = 0
    private var videoThread: Thread? = null
    private var audioThread: Thread? = null

    // Muxer bookkeeping (guarded by muxerLock).
    private val muxerLock = Any()
    private var videoTrack = -1
    private var audioTrack = -1
    private var muxerStarted = false
    private val pendingSamples = mutableListOf<PendingSample>()
    private var wroteAnySample = false

    // Timestamp bookkeeping.
    @Volatile private var videoBasePtsUs = -1L
    @Volatile private var pauseStartedAtMs = 0L
    @Volatile private var totalPausedMs = 0L
    @Volatile private var dropUntilKeyframe = false
    private var audioFramesWritten = 0L

    private data class PendingSample(
        val track: Int,
        val data: ByteArray,
        val ptsUs: Long,
        val flags: Int,
    )

    val isPaused: Boolean get() = paused.get()

    /** Create codecs + muxer + audio records. Throws on hard failure. */
    @SuppressLint("MissingPermission") // caller checked RECORD_AUDIO for mic sources
    fun prepare() {
        try {
            prepareInternal()
        } catch (t: Throwable) {
            // Don't leak half-created codecs/records into a retry.
            releaseAll()
            throw t
        }
    }

    private fun prepareInternal() {
        val videoFormat = MediaFormat.createVideoFormat(
            MediaFormat.MIMETYPE_VIDEO_AVC, width, height
        ).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, videoBitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, settings.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }
        videoCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
            configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = createInputSurface()
        }

        val audioFormat = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, outChannels
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, settings.audioBitrate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
        }
        audioCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }

        muxer = MediaMuxer(outputFd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        if (settings.audioSource == AudioSource.MICROPHONE ||
            settings.audioSource == AudioSource.BOTH) {
            micRecord = createMicRecord()
        }
        if (settings.audioSource == AudioSource.INTERNAL ||
            settings.audioSource == AudioSource.BOTH) {
            internalRecord = createInternalRecord()
        }
        if (micRecord == null && internalRecord == null) {
            throw IllegalStateException("No audio source could be opened")
        }
    }

    @SuppressLint("MissingPermission") // RECORD_AUDIO checked by caller
    private fun createMicRecord(): AudioRecord {
        // Prefer stereo, fall back to mono (duplicated later).
        for (channels in intArrayOf(2, 1)) {
            val mask = if (channels == 2) AudioFormat.CHANNEL_IN_STEREO
            else AudioFormat.CHANNEL_IN_MONO
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) continue
            val record = AudioRecord(
                MediaRecorder.AudioSource.MIC, sampleRate, mask,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, CHUNK_FRAMES * 2 * channels * 4)
            )
            if (record.state == AudioRecord.STATE_INITIALIZED) {
                micChannels = channels
                return record
            }
            record.release()
        }
        throw IllegalStateException("Microphone could not be opened (permission or in use?)")
    }

    @SuppressLint("MissingPermission") // playback capture via consented projection
    private fun createInternalRecord(): AudioRecord {
        // Playback capture: only media/game/unknown usages, bound to the
        // user-consented projection. Requires API 29+ (our minSdk).
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        for (channels in intArrayOf(2, 1)) {
            val mask = if (channels == 2) AudioFormat.CHANNEL_IN_STEREO
            else AudioFormat.CHANNEL_IN_MONO
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) continue
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(mask)
                .build()
            val record = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(config)
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBuf, CHUNK_FRAMES * 2 * channels * 4))
                .build()
            if (record.state == AudioRecord.STATE_INITIALIZED) {
                internalChannels = channels
                return record
            }
            record.release()
        }
        throw IllegalStateException(
            "Internal audio capture could not start on this device. " +
                "Try Microphone or No audio.")
    }

    fun start() {
        check(!running.get()) { "pipeline already running" }
        running.set(true)
        try {
            videoCodec?.start()
            audioCodec?.start()
            micRecord?.let { record ->
                record.startRecording()
                check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    "Microphone failed to start (permission revoked or in use?)"
                }
            }
            // V3 advanced audio: hardware effects on the mic session.
            // Availability is device-dependent; failure is non-fatal.
            micRecord?.let { record ->
                try {
                    if (settings.noiseSuppression && NoiseSuppressor.isAvailable()) {
                        noiseSuppressor = NoiseSuppressor.create(record.audioSessionId)
                            ?.apply { enabled = true }
                    }
                    if (settings.echoCancellation && AcousticEchoCanceler.isAvailable()) {
                        echoCanceler = AcousticEchoCanceler.create(record.audioSessionId)
                            ?.apply { enabled = true }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "audio effects unavailable", t)
                }
            }
            internalRecord?.let { record ->
                record.startRecording()
                check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    "Internal audio capture failed to start on this device"
                }
            }
        } catch (t: Throwable) {
            running.set(false)
            releaseAll()
            throw t
        }
        videoThread = thread(name = "leklaro-video-drain") { drainVideo() }
        audioThread = thread(name = "leklaro-audio") { captureAndEncodeAudio() }
    }

    fun pause() {
        if (!running.get() || paused.get()) return
        paused.set(true)
        pauseStartedAtMs = System.currentTimeMillis()
    }

    fun resume() {
        if (!paused.get()) return
        totalPausedMs += System.currentTimeMillis() - pauseStartedAtMs
        paused.set(false)
        dropUntilKeyframe = true
        try {
            videoCodec?.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
        } catch (t: Throwable) {
            Log.w(TAG, "sync frame request failed", t)
        }
    }

    /**
     * Stop everything and finalise the MP4.
     * @return true if at least one sample was muxed (file should be valid).
     */
    fun stop(): Boolean {
        if (!running.getAndSet(false)) {
            releaseAll()
            return wroteAnySample
        }
        stopRequested = true
        try {
            videoCodec?.signalEndOfInputStream()
        } catch (t: Throwable) {
            Log.w(TAG, "signalEndOfInputStream failed", t)
        }
        // Audio thread exits on stopRequested and queues EOS itself.
        // Never join ourselves (onError can originate on these threads).
        val current = Thread.currentThread()
        if (audioThread !== current) audioThread?.join(3_000)
        if (videoThread !== current) videoThread?.join(3_000)
        synchronized(muxerLock) {
            try {
                if (muxerStarted) muxer?.stop()
            } catch (t: Throwable) {
                Log.w(TAG, "muxer stop failed", t)
            }
        }
        releaseAll()
        return wroteAnySample
    }

    private fun releaseAll() {
        try { noiseSuppressor?.release() } catch (_: Throwable) {}
        noiseSuppressor = null
        try { echoCanceler?.release() } catch (_: Throwable) {}
        echoCanceler = null
        listOf(micRecord, internalRecord).forEach {
            try { it?.stop() } catch (_: Throwable) {}
            try { it?.release() } catch (_: Throwable) {}
        }
        micRecord = null
        internalRecord = null
        listOf(videoCodec, audioCodec).forEach {
            try { it?.stop() } catch (_: Throwable) {}
            try { it?.release() } catch (_: Throwable) {}
        }
        videoCodec = null
        audioCodec = null
        try { muxer?.release() } catch (_: Throwable) {}
        muxer = null
        try { inputSurface?.release() } catch (_: Throwable) {}
        inputSurface = null
    }

    // ---------------- video drain ----------------

    private fun drainVideo() {
        val codec = videoCodec ?: return
        val info = MediaCodec.BufferInfo()
        try {
            while (true) {
                val index = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        synchronized(muxerLock) {
                            videoTrack = muxer!!.addTrack(codec.outputFormat)
                            maybeStartMuxerLocked()
                        }
                    }
                    index >= 0 -> {
                        val buffer = codec.getOutputBuffer(index)
                        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (buffer != null && info.size > 0 && !isConfig) {
                            handleVideoSample(buffer, info)
                        }
                        val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        codec.releaseOutputBuffer(index, false)
                        if (eos) break
                    }
                    stopRequested && index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        // EOS should arrive after signalEndOfInputStream; if the
                        // encoder is stuck, don't hang the stop path forever.
                        if (!running.get()) break
                    }
                }
            }
        } catch (t: Throwable) {
            if (!stopRequested) onError("Video encoder error: ${t.message}")
            Log.e(TAG, "video drain failed", t)
        }
    }

    private fun handleVideoSample(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (videoBasePtsUs < 0) videoBasePtsUs = info.presentationTimeUs
        if (paused.get()) return
        val isKeyframe = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        if (dropUntilKeyframe) {
            if (!isKeyframe) return
            dropUntilKeyframe = false
        }
        val ptsUs = (info.presentationTimeUs - videoBasePtsUs -
            totalPausedMs * 1000).coerceAtLeast(0)
        val data = ByteArray(info.size)
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        buffer.get(data)
        writeSample(videoTrack, data, ptsUs, info.flags)
    }

    // ---------------- audio capture + encode ----------------

    private fun captureAndEncodeAudio() {
        val codec = audioCodec ?: return
        val micBuf = ShortArray(CHUNK_FRAMES * 2)
        val internalBuf = ShortArray(CHUNK_FRAMES * 2)
        try {
            while (!stopRequested) {
                val micStereo = readStereo(micRecord, micChannels, micBuf)
                val internalStereo = readStereo(internalRecord, internalChannels, internalBuf)
                if (paused.get()) continue // discard; timestamps freeze
                val mixed = when {
                    micStereo != null && internalStereo != null ->
                        NativeCore.mixPcmSafe(
                            internalStereo, micStereo,
                            settings.internalGain, settings.micGain)
                    micStereo != null -> scale(micStereo, settings.micGain)
                    internalStereo != null -> scale(internalStereo, settings.internalGain)
                    else -> ShortArray(CHUNK_FRAMES * CHANNELS) // silence keeps A/V in sync
                }
                if (onEnergy != null && (++energyCounter % 22 == 0)) {
                    try { onEnergy(NativeCore.levelRmsSafe(mixed)) } catch (_: Throwable) {}
                }
                queueAudioInput(codec, if (outChannels == 1) downmixMono(mixed) else mixed)
                drainAudioOutput(codec, endOfStream = false)
            }
            // End of stream.
            queueAudioInput(codec, ShortArray(0), eos = true)
            drainAudioOutput(codec, endOfStream = true)
        } catch (t: Throwable) {
            if (!stopRequested) onError("Audio pipeline error: ${t.message}")
            Log.e(TAG, "audio pipeline failed", t)
        }
    }

    /** Read one chunk and normalise to interleaved stereo. Null if no source. */
    private fun readStereo(record: AudioRecord?, channels: Int, scratch: ShortArray): ShortArray? {
        if (record == null) return null
        val want = CHUNK_FRAMES * channels
        var readTotal = 0
        while (readTotal < want && !stopRequested) {
            val n = record.read(scratch, readTotal, want - readTotal)
            if (n < 0) {
                // ERROR_DEAD_OBJECT / ERROR_INVALID_OPERATION: source died.
                // Surface it instead of silently muxing silence forever.
                throw IllegalStateException("Audio capture stopped unexpectedly (error $n)")
            }
            readTotal += n
        }
        if (readTotal == 0) return ShortArray(CHUNK_FRAMES * CHANNELS)
        return if (channels == 2) {
            scratch.copyOf(CHUNK_FRAMES * 2)
        } else {
            val out = ShortArray(CHUNK_FRAMES * 2)
            for (i in 0 until CHUNK_FRAMES) {
                val s = if (i < readTotal) scratch[i] else 0
                out[i * 2] = s
                out[i * 2 + 1] = s
            }
            out
        }
    }

    /** Stereo interleaved -> mono average (V3 mono output option). */
    private fun downmixMono(stereo: ShortArray): ShortArray {
        val out = ShortArray(stereo.size / 2)
        for (i in out.indices) {
            out[i] = ((stereo[i * 2].toInt() + stereo[i * 2 + 1].toInt()) / 2).toShort()
        }
        return out
    }

    private fun scale(samples: ShortArray, gain: Float): ShortArray {
        if (gain == 1.0f) return samples
        return NativeCore.mixPcmSafe(samples, ShortArray(0), gain, 0f)
    }

    private fun queueAudioInput(codec: MediaCodec, pcm: ShortArray, eos: Boolean = false) {
        val index = codec.dequeueInputBuffer(10_000)
        if (index < 0) return
        val buffer = codec.getInputBuffer(index) ?: return
        buffer.clear()
        val byteCount = minOf(pcm.size * 2, buffer.capacity())
        if (byteCount > 0) {
            val bytes = ByteArray(byteCount)
            ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .asShortBuffer().put(pcm, 0, byteCount / 2)
            buffer.put(bytes)
        }
        val frames = byteCount / 2 / outChannels
        val ptsUs = audioFramesWritten * 1_000_000L / sampleRate
        audioFramesWritten += frames
        codec.queueInputBuffer(
            index, 0, byteCount, ptsUs,
            if (eos) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
        )
    }

    private fun drainAudioOutput(codec: MediaCodec, endOfStream: Boolean) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = codec.dequeueOutputBuffer(info, if (endOfStream) 10_000 else 0)
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        audioTrack = muxer!!.addTrack(codec.outputFormat)
                        maybeStartMuxerLocked()
                    }
                }
                index >= 0 -> {
                    val buffer = codec.getOutputBuffer(index)
                    val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (buffer != null && info.size > 0 && !isConfig && !paused.get()) {
                        val data = ByteArray(info.size)
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        buffer.get(data)
                        writeSample(audioTrack, data, info.presentationTimeUs, info.flags)
                    }
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    codec.releaseOutputBuffer(index, false)
                    if (eos) return
                }
                else -> return
            }
        }
    }

    // ---------------- muxer ----------------

    private fun maybeStartMuxerLocked() {
        if (!muxerStarted && videoTrack >= 0 && audioTrack >= 0) {
            muxer?.start()
            muxerStarted = true
            for (sample in pendingSamples) {
                writeSampleLocked(sample.track, sample.data, sample.ptsUs, sample.flags)
            }
            pendingSamples.clear()
        }
    }

    private fun writeSample(track: Int, data: ByteArray, ptsUs: Long, flags: Int) {
        if (track < 0) return
        synchronized(muxerLock) {
            if (!muxerStarted) {
                if (pendingSamples.size < 600) {
                    pendingSamples += PendingSample(track, data, ptsUs, flags)
                }
                return
            }
            writeSampleLocked(track, data, ptsUs, flags)
        }
    }

    private fun writeSampleLocked(track: Int, data: ByteArray, ptsUs: Long, flags: Int) {
        val info = MediaCodec.BufferInfo().apply {
            set(0, data.size, ptsUs.coerceAtLeast(0),
                flags and MediaCodec.BUFFER_FLAG_KEY_FRAME)
        }
        try {
            muxer?.writeSampleData(track, ByteBuffer.wrap(data), info)
            wroteAnySample = true
        } catch (t: Throwable) {
            Log.w(TAG, "writeSampleData failed (track=$track pts=$ptsUs)", t)
        }
    }
}
