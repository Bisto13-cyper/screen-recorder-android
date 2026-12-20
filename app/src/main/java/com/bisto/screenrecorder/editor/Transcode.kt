package com.bisto.screenrecorder.editor

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.Surface
import com.bisto.screenrecorder.core.CrashLog
import com.bisto.screenrecorder.core.TranscriptSegment
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.roundToInt

/**
 * Re-encoding editor operations (the counterpart to the lossless
 * sample-copy operations in [VideoEditor] / [VideoEditorPro]).
 *
 * - [cropResize] decodes the video track with [MediaCodec] into a
 *   [SurfaceTexture], renders the centered crop rectangle (see
 *   [CropGeometry]) through OpenGL ES onto an H.264 encoder input surface,
 *   and sample-copies the audio track(s) unchanged into the same MP4.
 *   Rotation metadata is *baked into the pixels*: geometry is computed in
 *   display space and the output carries no orientation hint, so the crop
 *   aspect is what the user sees regardless of player rotation support.
 *   This always re-encodes — including [CropAspect.ORIGINAL] with no
 *   downscale — so it is slower than real time on some devices and loses
 *   a generation of quality; callers that need neither crop nor resize
 *   should prefer a sample-copy operation instead.
 * - [autoZoom] is the same decode/GL/encode pipeline with a *moving*
 *   crop: each frame's viewport comes from an [AutoZoomPlan] (captured
 *   taps + manual keyframes) sampled at the frame's rebased timestamp,
 *   and the GL quad's texture coordinates are updated per frame. Output
 *   keeps the source aspect and size (optionally downscaled).
 * - [silenceTrim] keeps a list of time ranges (e.g. the non-silent parts
 *   found by an analyser) and concatenates them by sample copy, like
 *   [VideoEditorPro.mergeCopy] but within one file. No re-encode, so each
 *   kept range can only start at the sync (key) frame at or before its
 *   requested start: up to one GOP (typically 1-2 s) of the preceding
 *   "silence" may survive at each join, audio included so A/V stay in
 *   sync. Frame-exact joins would need the decode/encode path.
 *
 * - [exportEdited] is the 1.5.0 session export: trim + ripple-deleted
 *   ranges (frames in deleted ranges are decoded but not rendered, so
 *   joins stay decodable; audio samples there are dropped and the rest
 *   rebased back-to-back), a GL filter preset, burned-in captions/text
 *   (bitmap overlay quad), an export preset's geometry/bitrate/fps caps,
 *   and an optional music/voiceover mix (see [MusicMixer]). With the
 *   Original preset and no effects/music it stays a lossless sample
 *   copy via [silenceTrim].
 *
 * Both write a new pending MediaStore entry in Movies/ScreenRecorder and
 * publish it only on success; the original is never modified. Both are
 * blocking — call them off the main thread. They never throw: failures
 * (including cancellation via `isCancelled`) come back as
 * [Result.failure] with a readable message, are logged via [CrashLog]
 * (cancellation excepted), and any half-written pending entry is deleted.
 * `onProgress` receives 0f..1f on the calling thread, throttled to 1%
 * steps; a throwing progress/cancellation callback cannot fail the export
 * (a throwing `isCancelled` is treated as "not cancelled").
 */
object Transcode {

    private const val MIME_AVC = "video/avc"
    private const val DEQUEUE_TIMEOUT_US = 10_000L

    /**
     * Crop the video to [aspect] (centered, display space), downscale so
     * the long edge is at most [maxLongEdge] (<= 0 means no cap; never
     * upscales), re-encode as H.264, sample-copy audio, and publish the
     * result as [outName] in Movies/ScreenRecorder. [outName] is
     * sanitized (path separators stripped, ".mp4" appended when missing,
     * blank falls back to "recording_crop.mp4").
     *
     * Limits: only the first video track is transcoded; audio must be
     * MP4-muxable as-is (AAC from this app's recordings is) or the export
     * fails rather than silently dropping sound. HDR/color metadata is
     * passed to the decoder when present but the output is plain SDR
     * H.264, so HDR sources will tone-map however the decoder/GL path
     * does by default. Bitrate follows the source bitrate scaled by the
     * pixel-count ratio when known, else an estimate from size/fps.
     */
    fun cropResize(
        context: Context,
        uri: Uri,
        aspect: CropAspect,
        maxLongEdge: Int,
        outName: String,
        onProgress: (Float) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): Result<Uri> = transcodeViewport(
        context = context,
        uri = uri,
        aspect = aspect,
        maxLongEdge = maxLongEdge,
        outName = outName,
        viewportProvider = null,
        opLabel = "cropResize",
        fallbackName = "recording_crop.mp4",
        failurePrefix = "Crop/resize",
        onProgress = onProgress,
        isCancelled = isCancelled,
    )

    /**
     * Export a copy that zooms into each tap / manual keyframe in [plan]
     * and back out (see [AutoZoomPlan.viewportAt] for the camera path),
     * re-encoded as H.264 with audio sample-copied, published as
     * [outName] in Movies/ScreenRecorder. The output keeps the source
     * aspect; [maxLongEdge] optionally downscales (<= 0 = full size,
     * never upscales). The original is never modified, and a cancelled
     * or failed export deletes its pending entry — same guarantees as
     * [cropResize], which this shares its pipeline with.
     *
     * Frame timestamps fed to the plan are rebased so the earliest
     * audio/video sample is ~0, matching the elapsed-time base tap
     * capture uses; expect alignment within a frame or two, not sample
     * exact. Fails immediately when [plan] has no keyframes.
     */
    fun autoZoom(
        context: Context,
        uri: Uri,
        plan: AutoZoomPlan,
        outName: String,
        maxLongEdge: Int = 0,
        onProgress: (Float) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): Result<Uri> {
        if (plan.isEmpty) {
            return failure(
                "autoZoom",
                "No taps or manual keyframes to zoom into. Enable the " +
                    "touch indicator before recording, or add a manual " +
                    "keyframe in the editor.",
            )
        }
        return transcodeViewport(
            context = context,
            uri = uri,
            aspect = CropAspect.ORIGINAL,
            maxLongEdge = maxLongEdge,
            outName = outName,
            viewportProvider = { timeMs -> plan.viewportAt(timeMs) },
            opLabel = "autoZoom",
            fallbackName = "recording_autozoom.mp4",
            failurePrefix = "Auto-zoom",
            onProgress = onProgress,
            isCancelled = isCancelled,
        )
    }

    /**
     * Export one [EditSession] (Recorder 1.5.0): applies trim, ripple
     * deletions, filter, caption burn-in ([segments] + session style),
     * text overlays and the [preset] geometry/caps, publishing
     * [outName] in Movies/ScreenRecorder. The original is never
     * modified; progress/cancel behave as in [cropResize].
     *
     * Path selection (see [ExportPresets.plan]): Original preset with
     * only trim/ripple/splits is a lossless sample copy; anything else
     * re-encodes through the GL pipeline. A music track additionally
     * renders to a cache temp file first, then [MusicMixer] mixes the
     * picked audio over/under the original and publishes the result —
     * if mixing fails the temp file is deleted and the failure reported
     * (no half-mixed file is published).
     */
    fun exportEdited(
        context: Context,
        uri: Uri,
        session: EditSession,
        segments: List<TranscriptSegment>,
        durationMs: Long,
        outName: String,
        preset: ExportPreset = session.preset,
        onProgress: (Float) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): Result<Uri> {
        val duration = if (durationMs > 0) durationMs
            else probeDurationMs(context, uri) ?: 0L
        if (duration <= 0) {
            return failure("exportEdited",
                "Could not read the recording's duration.")
        }
        val keepRanges = session.keepRanges(duration)
        if (keepRanges.isEmpty() ||
            keepRanges.sumOf { it.last - it.first } < 300
        ) {
            return failure("exportEdited",
                "Nothing left to export: the trim/ripple deletions " +
                    "remove (almost) the whole recording.")
        }
        val plan = ExportPresets.plan(preset, outName, session)
        val name = sanitizeOutName(outName, plan.outputName)
        if (!plan.needsReencode) {
            return silenceTrim(context, uri, keepRanges, name,
                onProgress, isCancelled)
        }
        val musicUri = session.musicUri?.let {
            try { Uri.parse(it) } catch (_: Throwable) { null }
        }
        if (musicUri == null) {
            return transcodeViewport(
                context = context, uri = uri,
                aspect = plan.aspect, maxLongEdge = plan.maxLongEdge,
                outName = name, viewportProvider = null,
                opLabel = "exportEdited",
                fallbackName = plan.outputName,
                failurePrefix = "Export",
                onProgress = onProgress, isCancelled = isCancelled,
                keepRanges = keepRanges, filter = session.filter,
                captionStyle = session.caption,
                captionSegments = segments, texts = session.texts,
                bitrateCapBps = plan.bitrateCapBps, fpsCap = plan.fpsCap,
            )
        }
        // Music: render the edited video+original audio to a temp file,
        // then mix. Progress: render 0..70%, mix 70..100%.
        val tempDir = File(context.cacheDir, "editor-export")
        val tempFile = File(tempDir,
            "mix_${System.currentTimeMillis()}.mp4")
        try {
            tempDir.mkdirs()
            val rendered = transcodeViewport(
                context = context, uri = uri,
                aspect = plan.aspect, maxLongEdge = plan.maxLongEdge,
                outName = name, viewportProvider = null,
                opLabel = "exportEdited",
                fallbackName = plan.outputName,
                failurePrefix = "Export",
                onProgress = { reportProgress(onProgress, it * 0.7f) },
                isCancelled = isCancelled,
                keepRanges = keepRanges, filter = session.filter,
                captionStyle = session.caption,
                captionSegments = segments, texts = session.texts,
                bitrateCapBps = plan.bitrateCapBps, fpsCap = plan.fpsCap,
                outputFile = tempFile,
            )
            rendered.getOrElse { return Result.failure(it) }
            if (cancelled(isCancelled)) {
                return failure("exportEdited", "Export cancelled.")
            }
            return MusicMixer.mix(
                context = context,
                videoFile = tempFile,
                musicUri = musicUri,
                musicVolume = session.musicVolume,
                originalVolume = session.originalVolume,
                outName = name,
                onProgress = {
                    reportProgress(onProgress, 0.7f + it * 0.3f)
                },
                isCancelled = isCancelled,
            )
        } finally {
            try { tempFile.delete() } catch (_: Throwable) {}
        }
    }

    /**
     * Shared decode/GL/encode pipeline. With [viewportProvider] null the
     * crop is the static centered [aspect] rectangle ([cropResize]);
     * otherwise [aspect] is ignored, the output is the full display
     * frame (optionally downscaled), and each frame's crop rectangle is
     * `viewportProvider(rebasedFrameTimeMs)` in normalized display
     * coordinates ([autoZoom]). A throwing provider falls back to the
     * full frame for that frame rather than failing the export.
     */
    private fun transcodeViewport(
        context: Context,
        uri: Uri,
        aspect: CropAspect,
        maxLongEdge: Int,
        outName: String,
        viewportProvider: ((Long) -> ZoomViewport)?,
        opLabel: String,
        fallbackName: String,
        failurePrefix: String,
        onProgress: (Float) -> Unit,
        isCancelled: () -> Boolean,
        keepRanges: List<LongRange>? = null,
        filter: FilterPreset = FilterPreset.NONE,
        captionStyle: CaptionStyle = CaptionStyle(),
        captionSegments: List<TranscriptSegment> = emptyList(),
        texts: List<TextOverlay> = emptyList(),
        bitrateCapBps: Int = 0,
        fpsCap: Int = 0,
        outputFile: File? = null,
    ): Result<Uri> {
        var videoExtractor: MediaExtractor? = null
        var audioExtractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var encoderSurface: Surface? = null
        var gl: GlCropRenderer? = null
        var muxer: MediaMuxer? = null
        var pfd: ParcelFileDescriptor? = null
        var pendingUri: Uri? = null
        var muxerStarted = false
        var completed = false
        return try {
            reportProgress(onProgress, 0f)
            if (cancelled(isCancelled)) throw TranscodeCancelledException()

            val videoEx = MediaExtractor().apply { setDataSource(context, uri, null) }
            videoExtractor = videoEx
            var videoIndex = -1
            val audioIndices = mutableListOf<Int>()
            var audioMaxInputSize = 64 * 1024
            for (i in 0 until videoEx.trackCount) {
                val format = videoEx.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                when {
                    mime.startsWith("video/") && videoIndex < 0 -> videoIndex = i
                    mime.startsWith("audio/") -> {
                        audioIndices += i
                        intOrNull(format, MediaFormat.KEY_MAX_INPUT_SIZE)?.let {
                            audioMaxInputSize = maxOf(audioMaxInputSize, it)
                        }
                    }
                }
            }
            if (videoIndex < 0) {
                return failure(opLabel, "The recording has no video track to crop.")
            }
            val srcFormat = videoEx.getTrackFormat(videoIndex)
            val srcMime = srcFormat.getString(MediaFormat.KEY_MIME).orEmpty()
            val srcW = intOrNull(srcFormat, MediaFormat.KEY_WIDTH) ?: 0
            val srcH = intOrNull(srcFormat, MediaFormat.KEY_HEIGHT) ?: 0
            if (srcW < 2 || srcH < 2) {
                return failure(
                    opLabel,
                    "Could not read the recording's frame size (${srcW}x$srcH).",
                )
            }
            videoEx.selectTrack(videoIndex)

            // Geometry in display space; rotation is baked in by the GL
            // texture coordinates, so the output needs no orientation hint.
            val rotation = probeRotation(context, uri)
            val displayW = if (rotation == 90 || rotation == 270) srcH else srcW
            val displayH = if (rotation == 90 || rotation == 270) srcW else srcH
            // A viewport provider (auto-zoom) overrides the static
            // aspect: output is the full display frame, cropped per
            // frame by the provider's normalized rectangle.
            val effectiveAspect = if (viewportProvider != null) {
                CropAspect.ORIGINAL
            } else {
                aspect
            }
            val rect = CropGeometry.cropRect(displayW, displayH, effectiveAspect)
            val (outW, outH) =
                CropGeometry.outputSize(displayW, displayH, effectiveAspect, maxLongEdge)
            if (rect[2] <= 0 || rect[3] <= 0 || outW <= 0 || outH <= 0) {
                return failure(
                    opLabel,
                    "The recording (${displayW}x$displayH) is too small to crop.",
                )
            }
            val durationUs = longOrNull(srcFormat, MediaFormat.KEY_DURATION)
                ?: (probeDurationMs(context, uri)?.times(1000) ?: 0L)
            val sourceFrameRate =
                (intOrNull(srcFormat, MediaFormat.KEY_FRAME_RATE) ?: 30)
                    .coerceIn(1, 60)
            // Preset fps cap: frames closer together than the cap are
            // decoded but not rendered (see the frame loop).
            val frameRate = if (fpsCap > 0) {
                minOf(sourceFrameRate, fpsCap)
            } else sourceFrameRate
            val estimatedBitRate = estimateBitRate(
                sourceBitRate = intOrNull(srcFormat, MediaFormat.KEY_BIT_RATE),
                cropPixels = rect[2].toLong() * rect[3].toLong(),
                outW = outW, outH = outH, frameRate = frameRate,
            )
            val bitRate = if (bitrateCapBps > 0) {
                minOf(estimatedBitRate, bitrateCapBps)
            } else estimatedBitRate
            // Ripple-delete / trim: source ms -> output ms (null = cut).
            val timeMap = keepRanges?.let { TimeMap(it) }
            if (timeMap != null && timeMap.totalOutputMs <= 0) {
                return failure(opLabel,
                    "Nothing left to export after trim/ripple deletions.")
            }

            val audioEx = if (audioIndices.isEmpty()) null else {
                MediaExtractor().apply { setDataSource(context, uri, null) }
                    .also { ex ->
                        audioExtractor = ex
                        audioIndices.forEach { ex.selectTrack(it) }
                    }
            }
            val audioFormats = audioIndices.associateWith { videoEx.getTrackFormat(it) }

            // Common A/V rebase point: the earliest first-sample time, so
            // output timestamps start near zero with sync preserved.
            val firstVideoUs = videoEx.sampleTime
            val firstAudioUs = audioEx?.sampleTime ?: -1L
            val baseUs = listOf(firstVideoUs, firstAudioUs)
                .filter { it >= 0 }.minOrNull() ?: 0L

            // Output is a pending MediaStore entry, or a plain temp file
            // when a second pass (music mix) will publish the result.
            val pending: Uri
            val muxerLocal: MediaMuxer
            if (outputFile != null) {
                outputFile.parentFile?.mkdirs()
                pending = Uri.fromFile(outputFile)
                muxerLocal = MediaMuxer(
                    outputFile.absolutePath,
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            } else {
                pending = insertPendingVideo(
                    context, sanitizeOutName(outName, fallbackName))
                    ?: return failure(
                        opLabel,
                        "Could not create the output in Movies/ScreenRecorder.")
                pendingUri = pending
                val pfdLocal = context.contentResolver
                    .openFileDescriptor(pending, "w")
                    ?: return failure(
                        opLabel, "Could not open the output file for writing.")
                pfd = pfdLocal
                muxerLocal = MediaMuxer(
                    pfdLocal.fileDescriptor,
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }
            muxer = muxerLocal
            muxerLocal.setOrientationHint(0) // rotation already baked in

            val encoderLocal = MediaCodec.createEncoderByType(MIME_AVC)
            encoder = encoderLocal
            val encoderFormat = MediaFormat.createVideoFormat(MIME_AVC, outW, outH).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }
            encoderLocal.configure(
                encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val encoderSurfaceLocal = encoderLocal.createInputSurface()
            encoderSurface = encoderSurfaceLocal
            encoderLocal.start()

            // EGL context is made current on this (calling) thread; the
            // decoder renders into the renderer's SurfaceTexture.
            val glLocal = GlCropRenderer(
                encoderSurface = encoderSurfaceLocal,
                outW = outW, outH = outH,
                srcW = srcW, srcH = srcH,
                texCoords = texCoordsForCrop(rect, displayW, displayH, rotation),
                filter = filter,
            )
            gl = glLocal
            glLocal.prepare()

            val decoderLocal = MediaCodec.createDecoderByType(srcMime)
            decoder = decoderLocal
            decoderLocal.configure(decoderFormat(srcFormat, srcMime, srcW, srcH),
                glLocal.decoderSurface, null, 0)
            decoderLocal.start()

            // ---- Transcode loop state ----
            var encoderDone = false
            var videoMuxTrack = -1
            val audioMuxTracks = HashMap<Int, Int>()
            var lastVideoWrittenUs = -1L
            val lastAudioWrittenUs = HashMap<Int, Long>()
            var audioDone = audioEx == null
            val audioBuffer = ByteBuffer.allocate(
                audioMaxInputSize.coerceIn(64 * 1024, 16 * 1024 * 1024))
            val audioInfo = MediaCodec.BufferInfo()
            var framesRendered = 0
            var lastRenderedOutputUs = -1L
            var overlayKey: String? = null
            var overlayBitmap: Bitmap? = null
            // Key whose render already failed (e.g. OOM): never retry
            // it per frame — that spammed the log and re-allocated a
            // full-frame bitmap for every frame of the export.
            var failedOverlayKey: String? = null
            var lastReported = -1f
            val progressSpanUs = (durationUs - baseUs).coerceAtLeast(1)

            /**
             * Drain encoded output into the muxer. The muxer starts here,
             * on the encoder's format-changed event (the first moment the
             * video format, including csd, is known): audio tracks are
             * added at the same time, before start, as MediaMuxer requires.
             * Audio samples are not read until then — the audio extractor
             * simply holds its position, so nothing is lost.
             */
            fun drainEncoder(firstTimeoutUs: Long) {
                var timeoutUs = firstTimeoutUs
                val info = MediaCodec.BufferInfo()
                while (!encoderDone) {
                    val index = encoderLocal.dequeueOutputBuffer(info, timeoutUs)
                    timeoutUs = 0
                    when {
                        index == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            check(!muxerStarted) { "Encoder format changed twice." }
                            videoMuxTrack = muxerLocal.addTrack(encoderLocal.outputFormat)
                            for ((extractorIndex, format) in audioFormats) {
                                audioMuxTracks[extractorIndex] = muxerLocal.addTrack(format)
                            }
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
                                    "Encoder produced data before its format."
                                }
                                val buffer = encoderLocal.getOutputBuffer(index)
                                    ?: throw IllegalStateException(
                                        "Encoder output buffer was null.")
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)
                                // MediaMuxer needs strictly increasing PTS
                                // per track; surface encoders normally
                                // honour the presentation times we set, so
                                // this only nudges pathological duplicates.
                                if (info.presentationTimeUs <= lastVideoWrittenUs) {
                                    info.presentationTimeUs = lastVideoWrittenUs + 1
                                }
                                muxerLocal.writeSampleData(videoMuxTrack, buffer, info)
                                lastVideoWrittenUs = info.presentationTimeUs
                            }
                            // Codec-config output is skipped: csd already
                            // travelled with addTrack's format.
                            encoderLocal.releaseOutputBuffer(index, false)
                            if (isEos) encoderDone = true
                        }
                        else -> return // deprecated buffers-changed etc.
                    }
                }
            }

            /**
             * Sample-copy audio with output PTS up to [upToOutputUs]
             * (the latest rendered video PTS), keeping the muxed file
             * roughly interleaved. Long.MAX_VALUE flushes to end of
             * stream. With a [timeMap], samples inside ripple-deleted
             * ranges are dropped and survivors rebased back-to-back.
             */
            fun pumpAudio(upToOutputUs: Long) {
                if (!muxerStarted || audioEx == null || audioDone) return
                while (true) {
                    if (cancelled(isCancelled)) throw TranscodeCancelledException()
                    val sampleUs = audioEx.sampleTime
                    if (sampleUs < 0) {
                        audioDone = true
                        return
                    }
                    val rebasedUs = (sampleUs - baseUs).coerceAtLeast(0)
                    val outputUs = if (timeMap == null) rebasedUs
                        else timeMap.mapMs(rebasedUs / 1000)?.times(1000)
                    if (outputUs != null && outputUs > upToOutputUs) return
                    val muxTrack = audioMuxTracks[audioEx.sampleTrackIndex]
                    if (muxTrack != null && outputUs != null) {
                        audioBuffer.clear()
                        val size = audioEx.readSampleData(audioBuffer, 0)
                        if (size > 0 && outputUs > (lastAudioWrittenUs[muxTrack] ?: -1L)) {
                            audioInfo.offset = 0
                            audioInfo.size = size
                            audioInfo.presentationTimeUs = outputUs
                            audioInfo.flags = if (
                                audioEx.sampleFlags and
                                    MediaExtractor.SAMPLE_FLAG_SYNC != 0
                            ) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                            muxerLocal.writeSampleData(muxTrack, audioBuffer, audioInfo)
                            lastAudioWrittenUs[muxTrack] = outputUs
                        }
                    }
                    if (!audioEx.advance()) {
                        audioDone = true
                        return
                    }
                }
            }

            /**
             * Burned-in overlay bitmap for a source time, re-rendered
             * only when the visible caption/text state changes. Null
             * when nothing is visible (GL overlay pass skipped). A
             * rendering failure disables overlays for that frame rather
             * than failing the export.
             */
            fun overlayFor(sourceMs: Long): Bitmap? {
                if (!captionStyle.enabled && texts.isEmpty()) return null
                var key: String? = null
                return try {
                    val captionText = if (captionStyle.enabled) {
                        OverlayRenderer.activeCaption(captionSegments, sourceMs)
                    } else null
                    val active = OverlayRenderer.activeTexts(texts, sourceMs)
                    key = OverlayRenderer.cacheKey(
                        outW, outH, captionText, captionStyle, active)
                    when {
                        key == overlayKey -> overlayBitmap
                        // This exact overlay already failed once; skip
                        // it (no retry, no repeat log) until the
                        // visible caption/text state changes the key.
                        key == failedOverlayKey -> null
                        else -> {
                            val previous = overlayBitmap
                            overlayBitmap = OverlayRenderer.render(
                                outW, outH, captionText, captionStyle, active)
                            overlayKey = key
                            // The GL texture holds its own copy of the
                            // old bitmap; safe to recycle after
                            // replacement.
                            if (previous !== overlayBitmap) {
                                previous?.recycle()
                            }
                            overlayBitmap
                        }
                    }
                } catch (t: Throwable) {
                    if (key != null && key != failedOverlayKey) {
                        failedOverlayKey = key
                        CrashLog.logError("Transcode.overlay", t)
                    }
                    null
                }
            }

            var inputDone = false
            var decoderDone = false
            val decoderInfo = MediaCodec.BufferInfo()
            while (!encoderDone) {
                if (cancelled(isCancelled)) throw TranscodeCancelledException()
                // Keep the encoder drained so its input surface queue
                // cannot fill up and block eglSwapBuffers below.
                drainEncoder(0)

                if (!inputDone) {
                    val inputIndex = decoderLocal.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val inputBuffer = decoderLocal.getInputBuffer(inputIndex)
                            ?: throw IllegalStateException("Decoder input buffer was null.")
                        inputBuffer.clear()
                        val size = videoEx.readSampleData(inputBuffer, 0)
                        if (size < 0) {
                            decoderLocal.queueInputBuffer(
                                inputIndex, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputDone = true
                        } else {
                            decoderLocal.queueInputBuffer(
                                inputIndex, 0, size,
                                videoEx.sampleTime.coerceAtLeast(0), 0,
                            )
                            videoEx.advance()
                        }
                    }
                }

                if (!decoderDone) {
                    val outputIndex =
                        decoderLocal.dequeueOutputBuffer(decoderInfo, DEQUEUE_TIMEOUT_US)
                    if (outputIndex >= 0) {
                        val isEos = decoderInfo.flags and
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        val render = decoderInfo.size > 0
                        val ptsUs = decoderInfo.presentationTimeUs
                        // Pace the decoder one frame at a time: releasing
                        // the next frame before consuming this one would
                        // let SurfaceTexture drop it (it keeps only the
                        // most recent image).
                        if (render) glLocal.resetFrameFlag()
                        decoderLocal.releaseOutputBuffer(outputIndex, render)
                        if (render) {
                            glLocal.awaitFrame { cancelled(isCancelled) }
                            val rebasedUs = (ptsUs - baseUs).coerceAtLeast(0)
                            if (viewportProvider != null) {
                                // Moving crop (auto-zoom): sample the
                                // plan at this frame's rebased time and
                                // retarget the GL quad. A broken
                                // provider shows the full frame instead
                                // of failing the whole export.
                                val viewport = try {
                                    viewportProvider(rebasedUs / 1000)
                                } catch (_: Throwable) {
                                    ZoomViewport.FULL_FRAME
                                }
                                glLocal.setTexCoords(
                                    texCoordsForViewport(viewport, rotation),
                                )
                            }
                            // Ripple delete/trim: frames in cut ranges
                            // are decoded (keeps the decoder chain
                            // valid) but not rendered; survivors get
                            // back-to-back output timestamps.
                            val sourceMs = rebasedUs / 1000
                            val outputUs = if (timeMap == null) rebasedUs
                                else timeMap.mapMs(sourceMs)?.times(1000)
                            val minFrameIntervalUs = if (fpsCap > 0) {
                                1_000_000L / fpsCap
                            } else 0L
                            val tooSoon = minFrameIntervalUs > 0 &&
                                lastRenderedOutputUs >= 0 &&
                                outputUs != null &&
                                outputUs - lastRenderedOutputUs <
                                    minFrameIntervalUs * 9 / 10
                            if (outputUs != null && !tooSoon) {
                                glLocal.drawFrame(
                                    presentationTimeNs = outputUs * 1000,
                                    overlay = overlayFor(sourceMs),
                                )
                                framesRendered++
                                lastRenderedOutputUs = outputUs
                                drainEncoder(0)
                                pumpAudio(outputUs)
                            }
                            if (durationUs > 0) {
                                val progress =
                                    (rebasedUs.toFloat() / progressSpanUs)
                                        .coerceIn(0f, 1f)
                                if (progress - lastReported >= 0.01f) {
                                    lastReported = progress
                                    reportProgress(onProgress, progress)
                                }
                            }
                        }
                        if (isEos) {
                            decoderDone = true
                            encoderLocal.signalEndOfInputStream()
                        }
                    }
                    // INFO_OUTPUT_FORMAT_CHANGED / TRY_AGAIN_LATER: the GL
                    // crop uses source dimensions, nothing to do.
                } else {
                    // Decoder finished; wait for the encoder's EOS output.
                    drainEncoder(DEQUEUE_TIMEOUT_US)
                }
            }
            // Any audio past the last video frame (or all of it, if the
            // video was shorter) still belongs in the file.
            pumpAudio(Long.MAX_VALUE)

            if (framesRendered == 0) {
                return failure(opLabel, "No video frames could be decoded.")
            }
            muxerLocal.stop()
            muxerStarted = false

            if (outputFile == null) publish(context, pending)
            completed = true
            reportProgress(onProgress, 1f)
            Result.success(pending)
        } catch (e: TranscodeCancelledException) {
            Result.failure(IllegalStateException(e.message))
        } catch (t: Throwable) {
            failure(
                opLabel,
                "$failurePrefix failed: ${t.message ?: t.javaClass.simpleName}",
                t,
            )
        } finally {
            // Reverse dependency order: codecs, then GL (which wraps the
            // encoder surface), then the surface, muxer and extractors.
            try { decoder?.stop() } catch (_: Throwable) {}
            try { decoder?.release() } catch (_: Throwable) {}
            try { encoder?.stop() } catch (_: Throwable) {}
            try { encoder?.release() } catch (_: Throwable) {}
            try { gl?.release() } catch (_: Throwable) {}
            try { encoderSurface?.release() } catch (_: Throwable) {}
            if (muxerStarted) {
                try { muxer?.stop() } catch (_: Throwable) {
                    // Already failing; the pending entry is deleted below.
                }
            }
            try { muxer?.release() } catch (_: Throwable) {}
            try { pfd?.close() } catch (_: Throwable) {}
            try { videoExtractor?.release() } catch (_: Throwable) {}
            try { audioExtractor?.release() } catch (_: Throwable) {}
            if (!completed) {
                pendingUri?.let { deleteQuietly(context, it) }
                // A failed temp render must not linger in cache.
                try { outputFile?.delete() } catch (_: Throwable) {}
            }
        }
    }

    /**
     * Concatenate the [keepRanges] of one recording into [outName] by
     * sample copy (no re-encode; same codec, rotation metadata kept).
     *
     * [keepRanges] are **milliseconds**, inclusive at both ends
     * (e.g. `0L..5_000L`). They are clamped to the recording, sorted, and
     * overlapping/adjacent ranges merged; empty or inverted ranges are
     * dropped. Fails when nothing usable remains.
     *
     * Each range is copied with a fresh extractor seeked to the sync
     * frame at or before its start (see the class KDoc for the keyframe
     * caveat), and timestamps are rebased so ranges play back-to-back
     * with no gap and no overlap: a range occupies its nominal span
     * (requested end minus actual keyframe start, so a static last frame
     * still displays for its full duration), extended by 1 us when the
     * previous range's last sample would otherwise collide with the next
     * range's first. A range that yields no samples is skipped without
     * leaving a gap.
     */
    fun silenceTrim(
        context: Context,
        uri: Uri,
        keepRanges: List<LongRange>,
        outName: String,
        onProgress: (Float) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): Result<Uri> {
        var probeExtractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var pfd: ParcelFileDescriptor? = null
        var pendingUri: Uri? = null
        var muxerStarted = false
        var completed = false
        return try {
            reportProgress(onProgress, 0f)
            if (cancelled(isCancelled)) throw TranscodeCancelledException()

            val probeEx = MediaExtractor().apply { setDataSource(context, uri, null) }
            probeExtractor = probeEx
            val trackIndices = mutableListOf<Int>()
            var maxInputSize = 1024 * 1024
            var trackDurationUs = 0L
            for (i in 0 until probeEx.trackCount) {
                val format = probeEx.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    trackIndices += i
                    intOrNull(format, MediaFormat.KEY_MAX_INPUT_SIZE)?.let {
                        maxInputSize = maxOf(maxInputSize, it)
                    }
                    longOrNull(format, MediaFormat.KEY_DURATION)?.let {
                        trackDurationUs = maxOf(trackDurationUs, it)
                    }
                }
            }
            if (trackIndices.isEmpty()) {
                return failure("silenceTrim", "The recording has no audio or video track.")
            }
            val durationMs = probeDurationMs(context, uri)
                ?: (trackDurationUs / 1000).takeIf { it > 0 }
                ?: return failure("silenceTrim", "Could not read the recording's duration.")
            val ranges = normalizeKeepRanges(keepRanges, durationMs)
            if (ranges.isEmpty()) {
                return failure(
                    "silenceTrim",
                    "No usable keep-ranges: every range was empty or outside the recording.",
                )
            }
            val rotation = probeRotation(context, uri)

            val pending = insertPendingVideo(
                context, sanitizeOutName(outName, "recording_trimmed.mp4"))
                ?: return failure(
                    "silenceTrim", "Could not create the output in Movies/ScreenRecorder.")
            pendingUri = pending
            val pfdLocal = context.contentResolver.openFileDescriptor(pending, "w")
                ?: return failure("silenceTrim", "Could not open the output file for writing.")
            pfd = pfdLocal
            val muxerLocal = MediaMuxer(
                pfdLocal.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = muxerLocal

            // Muxer formats (and their csd) come from the source file, so
            // every segment's samples fit them by construction.
            val trackMap = HashMap<Int, Int>()
            for (i in trackIndices) {
                trackMap[i] = muxerLocal.addTrack(probeEx.getTrackFormat(i))
            }
            if (rotation != 0) muxerLocal.setOrientationHint(rotation)
            // Formats are copied into the muxer; the probe is done.
            try { probeEx.release() } catch (_: Throwable) {}
            probeExtractor = null

            muxerLocal.start()
            muxerStarted = true

            val buffer = ByteBuffer.allocate(
                maxInputSize.coerceIn(64 * 1024, 16 * 1024 * 1024))
            val info = MediaCodec.BufferInfo()
            val lastWrittenUs = HashMap<Int, Long>()
            var lastWrittenOverallUs = -1L
            var outputOffsetUs = 0L
            var totalWritten = 0
            val totalKeptMs = ranges.sumOf { it.last - it.first }.coerceAtLeast(1)
            var completedKeptMs = 0L
            var lastReported = -1f

            for (range in ranges) {
                if (cancelled(isCancelled)) throw TranscodeCancelledException()
                val startUs = range.first * 1000
                val endUs = range.last * 1000
                var segmentWritten = 0
                var segmentSpanUs: Long
                var extractor: MediaExtractor? = null
                try {
                    val ex = MediaExtractor().apply { setDataSource(context, uri, null) }
                    extractor = ex
                    trackIndices.forEach { ex.selectTrack(it) }
                    if (startUs > 0) {
                        // Land on the sync sample at/before the requested
                        // start; copying from a non-sync frame would not
                        // decode. Audio is kept from the same point.
                        ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    }
                    val firstSampleUs = ex.sampleTime
                    val actualStartUs = when {
                        firstSampleUs < 0 -> startUs
                        startUs > 0 -> minOf(startUs, firstSampleUs)
                        else -> minOf(0L, firstSampleUs)
                    }
                    segmentSpanUs = (endUs - actualStartUs).coerceAtLeast(0)

                    while (true) {
                        if (cancelled(isCancelled)) throw TranscodeCancelledException()
                        val sampleUs = ex.sampleTime
                        if (sampleUs < 0) break // end of stream
                        // Samples are roughly chronological across tracks;
                        // allow slack so a track running ahead does not
                        // cut off another still inside the range.
                        if (sampleUs > endUs + 2_000_000) break

                        val muxTrack = trackMap[ex.sampleTrackIndex]
                        if (muxTrack != null && sampleUs in actualStartUs..endUs) {
                            buffer.clear()
                            val size = ex.readSampleData(buffer, 0)
                            if (size > 0) {
                                val ptsUs = outputOffsetUs + (sampleUs - actualStartUs)
                                // Strictly increasing per track, or the
                                // muxer throws; duplicates are dropped.
                                if (ptsUs > (lastWrittenUs[muxTrack] ?: -1L)) {
                                    info.offset = 0
                                    info.size = size
                                    info.presentationTimeUs = ptsUs
                                    info.flags = if (
                                        ex.sampleFlags and
                                            MediaExtractor.SAMPLE_FLAG_SYNC != 0
                                    ) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                                    muxerLocal.writeSampleData(muxTrack, buffer, info)
                                    lastWrittenUs[muxTrack] = ptsUs
                                    lastWrittenOverallUs =
                                        maxOf(lastWrittenOverallUs, ptsUs)
                                    segmentWritten++
                                }
                            }
                        }
                        val withinMs = ((sampleUs - startUs) / 1000)
                            .coerceIn(0, range.last - range.first)
                        val progress = ((completedKeptMs + withinMs).toFloat() /
                            totalKeptMs).coerceIn(0f, 1f)
                        if (progress - lastReported >= 0.01f) {
                            lastReported = progress
                            reportProgress(onProgress, progress)
                        }
                        if (!ex.advance()) break
                    }
                } finally {
                    try { extractor?.release() } catch (_: Throwable) {}
                }

                if (segmentWritten > 0) {
                    totalWritten += segmentWritten
                    // Next range starts after this one's nominal span, but
                    // never at or before the last written sample (a sample
                    // exactly at the range end would otherwise collide
                    // with the next range's keyframe and get dropped).
                    outputOffsetUs = maxOf(
                        outputOffsetUs + segmentSpanUs,
                        lastWrittenOverallUs + 1,
                    )
                }
                completedKeptMs += range.last - range.first
            }

            if (totalWritten == 0) {
                return failure(
                    "silenceTrim",
                    "No samples fell inside the keep-ranges; nothing was exported.",
                )
            }
            muxerLocal.stop()
            muxerStarted = false

            publish(context, pending)
            completed = true
            reportProgress(onProgress, 1f)
            Result.success(pending)
        } catch (e: TranscodeCancelledException) {
            Result.failure(IllegalStateException(e.message))
        } catch (t: Throwable) {
            failure(
                "silenceTrim",
                "Silence trim failed: ${t.message ?: t.javaClass.simpleName}",
                t,
            )
        } finally {
            if (muxerStarted) {
                try { muxer?.stop() } catch (_: Throwable) {
                    // Already failing; the pending entry is deleted below.
                }
            }
            try { muxer?.release() } catch (_: Throwable) {}
            try { pfd?.close() } catch (_: Throwable) {}
            try { probeExtractor?.release() } catch (_: Throwable) {}
            if (!completed) pendingUri?.let { deleteQuietly(context, it) }
        }
    }

    // ---- Pure helpers ----

    /**
     * Clamp [keepRanges] (ms, inclusive) into `[0, durationMs]`, drop
     * empty/inverted ones, sort, and merge overlapping or adjacent
     * ranges. A range whose clamped end equals its start is zero-length
     * and dropped, so a surviving range always spans at least 1 ms.
     */
    private fun normalizeKeepRanges(
        keepRanges: List<LongRange>,
        durationMs: Long,
    ): List<LongRange> {
        if (durationMs <= 0) return emptyList()
        val clamped = keepRanges.mapNotNull { range ->
            val first = range.first.coerceIn(0, durationMs)
            val last = range.last.coerceIn(0, durationMs)
            if (last > first) first..last else null
        }.sortedBy { it.first }
        val merged = mutableListOf<LongRange>()
        for (range in clamped) {
            val previous = merged.lastOrNull()
            if (previous != null && range.first <= previous.last + 1) {
                merged[merged.lastIndex] =
                    previous.first..maxOf(previous.last, range.last)
            } else {
                merged += range
            }
        }
        return merged
    }

    /**
     * Texture coordinates (u, v) for the four quad corners in triangle
     * strip order (bottom-left, bottom-right, top-left, top-right) that
     * sample exactly [rect] (display space) out of the stored frame.
     *
     * Display point (dx, dy) (normalized, y down) maps to stored point
     * (sx, sy) by inverting the clockwise rotation metadata, and the GL
     * texture coordinate is (sx, 1 - sy) — the same convention FrameTee's
     * fixed coordinates use, before the SurfaceTexture transform matrix
     * is applied in the shader.
     */
    private fun texCoordsForCrop(
        rect: IntArray,
        displayW: Int,
        displayH: Int,
        rotation: Int,
    ): FloatArray = texCoordsForNormalized(
        left = rect[0].toFloat() / displayW,
        top = rect[1].toFloat() / displayH,
        right = (rect[0] + rect[2]).toFloat() / displayW,
        bottom = (rect[1] + rect[3]).toFloat() / displayH,
        rotation = rotation,
    )

    /**
     * Texture coordinates sampling exactly [viewport] (normalized
     * display space, clamped into the frame) — the per-frame auto-zoom
     * counterpart of [texCoordsForCrop].
     */
    private fun texCoordsForViewport(
        viewport: ZoomViewport,
        rotation: Int,
    ): FloatArray {
        val left = viewport.left.coerceIn(0f, 1f)
        val top = viewport.top.coerceIn(0f, 1f)
        val right = (viewport.left + viewport.width).coerceIn(left, 1f)
        val bottom = (viewport.top + viewport.height).coerceIn(top, 1f)
        return texCoordsForNormalized(left, top, right, bottom, rotation)
    }

    private fun texCoordsForNormalized(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        rotation: Int,
    ): FloatArray {
        val corners = arrayOf(
            left to bottom, right to bottom, // bottom-left, bottom-right
            left to top, right to top,       // top-left, top-right
        )
        val coords = FloatArray(8)
        corners.forEachIndexed { index, (dx, dy) ->
            val (sx, sy) = when (rotation) {
                90 -> dy to (1f - dx)
                180 -> (1f - dx) to (1f - dy)
                270 -> (1f - dy) to dx
                else -> dx to dy
            }
            coords[index * 2] = sx
            coords[index * 2 + 1] = 1f - sy
        }
        return coords
    }

    /**
     * Output bitrate: the source bitrate scaled by the output/crop pixel
     * ratio when known (same bits per pixel as the original), else a
     * 0.15 bits-per-pixel-per-frame estimate. Clamped to a sane H.264
     * range for screen content.
     */
    private fun estimateBitRate(
        sourceBitRate: Int?,
        cropPixels: Long,
        outW: Int,
        outH: Int,
        frameRate: Int,
    ): Int {
        val outPixels = outW.toLong() * outH.toLong()
        val estimated = if (sourceBitRate != null && sourceBitRate > 0 &&
            cropPixels > 0
        ) {
            sourceBitRate.toDouble() * outPixels.toDouble() / cropPixels.toDouble()
        } else {
            outPixels.toDouble() * frameRate * 0.15
        }
        return estimated.roundToInt().coerceIn(400_000, 40_000_000)
    }

    /**
     * Decoder format rebuilt from the source track: codec-specific data
     * and color metadata are copied, but rotation is deliberately left
     * out so the decoder cannot apply it on top of the GL rotation.
     */
    private fun decoderFormat(
        srcFormat: MediaFormat,
        mime: String,
        srcW: Int,
        srcH: Int,
    ): MediaFormat {
        val format = MediaFormat.createVideoFormat(mime, srcW, srcH)
        for (key in listOf("csd-0", "csd-1", "csd-2", MediaFormat.KEY_HDR_STATIC_INFO)) {
            if (srcFormat.containsKey(key)) {
                try {
                    srcFormat.getByteBuffer(key)?.let { format.setByteBuffer(key, it.duplicate()) }
                } catch (_: Throwable) {
                    // A malformed optional buffer must not block decoding;
                    // csd problems will surface at configure time instead.
                }
            }
        }
        for (key in listOf(
            MediaFormat.KEY_MAX_INPUT_SIZE,
            MediaFormat.KEY_COLOR_STANDARD,
            MediaFormat.KEY_COLOR_RANGE,
            MediaFormat.KEY_COLOR_TRANSFER,
        )) {
            intOrNull(srcFormat, key)?.let { format.setInteger(key, it) }
        }
        return format
    }

    private fun intOrNull(format: MediaFormat, key: String): Int? = try {
        if (format.containsKey(key)) format.getInteger(key) else null
    } catch (_: Throwable) {
        null // e.g. frame rate stored as float by some muxers
    }

    private fun longOrNull(format: MediaFormat, key: String): Long? = try {
        if (format.containsKey(key)) format.getLong(key) else null
    } catch (_: Throwable) {
        null
    }

    /** Strip path separators, ensure ".mp4", fall back when blank. */
    private fun sanitizeOutName(outName: String, fallback: String): String {
        val cleaned = outName.trim()
            .replace('/', '_').replace('\\', '_')
            .trim()
        if (cleaned.isBlank() || cleaned.equals(".mp4", ignoreCase = true)) {
            return fallback
        }
        return if (cleaned.endsWith(".mp4", ignoreCase = true)) cleaned
        else "$cleaned.mp4"
    }

    // ---- Probing / MediaStore helpers (duplicated from VideoEditorPro) ----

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

    private fun publish(context: Context, uri: Uri) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.IS_PENDING, 0)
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

    private fun cancelled(isCancelled: () -> Boolean): Boolean = try {
        isCancelled()
    } catch (_: Throwable) {
        false
    }

    /** Log via [CrashLog] and wrap as [Result.failure]; never throws. */
    private fun <T> failure(
        where: String,
        message: String,
        cause: Throwable? = null,
    ): Result<T> {
        val error = IllegalStateException(message, cause)
        CrashLog.logError("Transcode.$where", error)
        return Result.failure(error)
    }
}

/**
 * EGL/OpenGL bridge between decoder and encoder for [Transcode.cropResize]:
 * the decoder renders into [decoderSurface] (a [SurfaceTexture] over an
 * external OES texture, same shaders as FrameTee), and each frame is drawn
 * as a full-screen quad whose texture coordinates select the crop
 * rectangle, onto the encoder's input surface.
 *
 * Threading: [prepare], [drawFrame] and [release] must run on the thread
 * that owns the transcode loop (the EGL context is made current there).
 * Frame-available callbacks arrive on a dedicated [HandlerThread] — the
 * calling thread has no Looper — and only set a flag the loop waits on in
 * [awaitFrame]; `updateTexImage` itself happens on the GL thread.
 */
private class GlCropRenderer(
    private val encoderSurface: Surface,
    private val outW: Int,
    private val outH: Int,
    private val srcW: Int,
    private val srcH: Int,
    texCoords: FloatArray,
    private val filter: FilterPreset = FilterPreset.NONE,
) {
    private var eglDisplay: EGLDisplay? = null
    private var eglContext: EGLContext? = null
    private var eglSurface: EGLSurface? = null
    private var program = 0
    private var overlayProgram = 0
    private var textureId = 0
    private var overlayTextureId = 0
    /** Bitmap currently uploaded to [overlayTextureId] (identity check). */
    private var uploadedOverlay: Bitmap? = null
    private var surfaceTexture: SurfaceTexture? = null
    private var callbackThread: HandlerThread? = null

    /** Surface to hand to the decoder's `configure`. Valid after [prepare]. */
    var decoderSurface: Surface? = null
        private set

    private val frameLock = Object()
    @Volatile private var frameAvailable = false

    private val quadCoords: FloatBuffer = floatBuffer(QUAD)
    // Bitmap rows are top-first, so v=1 is the bitmap's bottom edge:
    // bottom-left vertex samples (0,1), top-left samples (0,0).
    private val overlayTexCoords: FloatBuffer = floatBuffer(
        floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f))
    private val texCoordBuffer: FloatBuffer = floatBuffer(texCoords)

    /** Create EGL context/surface, program, texture and decoder surface. */
    fun prepare() {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "No EGL display." }
        eglDisplay = display
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) {
            "eglInitialize failed."
        }
        val config = chooseConfig(display)
        val contextAttribs =
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        val context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed." }
        eglContext = context
        val surface = EGL14.eglCreateWindowSurface(
            display, config, encoderSurface, intArrayOf(EGL14.EGL_NONE), 0)
        check(surface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed." }
        eglSurface = surface
        check(EGL14.eglMakeCurrent(display, surface, surface, context)) {
            "eglMakeCurrent failed."
        }

        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        overlayProgram = buildProgram(OVERLAY_VERTEX_SHADER,
            OVERLAY_FRAGMENT_SHADER)
        textureId = createExternalTexture()
        overlayTextureId = createOverlayTexture()
        val thread = HandlerThread("leklaro-transcode-frames").apply { start() }
        callbackThread = thread
        val st = SurfaceTexture(textureId).apply {
            setDefaultBufferSize(srcW, srcH)
            setOnFrameAvailableListener(
                {
                    synchronized(frameLock) {
                        frameAvailable = true
                        frameLock.notifyAll()
                    }
                },
                Handler(thread.looper),
            )
        }
        surfaceTexture = st
        decoderSurface = Surface(st)
    }

    /**
     * Retarget the quad's texture coordinates for the next [drawFrame]
     * (auto-zoom's moving crop). [coords] must hold 8 floats in the same
     * corner order as the constructor's; anything else is ignored so a
     * bad provider result cannot corrupt the buffer. GL thread only,
     * like [drawFrame].
     */
    fun setTexCoords(coords: FloatArray) {
        if (coords.size != 8) return
        texCoordBuffer.position(0)
        texCoordBuffer.put(coords)
        texCoordBuffer.position(0)
    }

    /** Clear the frame flag before releasing a decoder frame to render. */
    fun resetFrameFlag() {
        synchronized(frameLock) { frameAvailable = false }
    }

    /**
     * Wait until the released decoder frame lands in the SurfaceTexture.
     * Throws [TranscodeCancelledException] on cancellation, or
     * IllegalStateException after [FRAME_WAIT_TIMEOUT_MS] so a wedged
     * decoder fails the export instead of hanging it forever.
     */
    fun awaitFrame(isCancelled: () -> Boolean) {
        val deadline = System.currentTimeMillis() + FRAME_WAIT_TIMEOUT_MS
        synchronized(frameLock) {
            while (!frameAvailable) {
                if (isCancelled()) throw TranscodeCancelledException()
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) {
                    throw IllegalStateException(
                        "Decoder frame did not arrive within " +
                            "${FRAME_WAIT_TIMEOUT_MS} ms.")
                }
                frameLock.wait(minOf(remaining, 100))
            }
            frameAvailable = false
        }
    }

    /**
     * Consume the pending decoder frame, draw the crop quad, stamp it
     * with [presentationTimeNs] (the encoder turns this into the output
     * PTS) and swap it into the encoder.
     */
    fun drawFrame(presentationTimeNs: Long, overlay: Bitmap? = null) {
        val display = eglDisplay ?: throw IllegalStateException("GL not prepared.")
        val surface = eglSurface ?: throw IllegalStateException("GL not prepared.")
        val st = surfaceTexture ?: throw IllegalStateException("GL not prepared.")
        st.updateTexImage()
        val transform = FloatArray(16)
        st.getTransformMatrix(transform)

        GLES20.glViewport(0, 0, outW, outH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        val posLoc = GLES20.glGetAttribLocation(program, "aPosition")
        val texLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uTexture"), 0)
        GLES20.glUniformMatrix4fv(
            GLES20.glGetUniformLocation(program, "uTexMatrix"), 1, false, transform, 0)
        GLES20.glUniform1f(
            GLES20.glGetUniformLocation(program, "uBrightness"),
            filter.brightness)
        GLES20.glUniform1f(
            GLES20.glGetUniformLocation(program, "uContrast"),
            filter.contrast)
        GLES20.glUniform1f(
            GLES20.glGetUniformLocation(program, "uSaturation"),
            filter.saturation)
        GLES20.glUniform1f(
            GLES20.glGetUniformLocation(program, "uTemperature"),
            filter.temperature)
        GLES20.glUniform1f(
            GLES20.glGetUniformLocation(program, "uGrayscale"),
            filter.grayscale)
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 0, quadCoords)
        GLES20.glEnableVertexAttribArray(texLoc)
        GLES20.glVertexAttribPointer(
            texLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(posLoc)
        GLES20.glDisableVertexAttribArray(texLoc)

        // Burned-in captions/text: alpha-blended full-frame bitmap quad
        // over the filtered video. The texture re-uploads only when the
        // overlay bitmap instance changes (caption/text state changed).
        if (overlay != null && !overlay.isRecycled) {
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(
                GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            GLES20.glUseProgram(overlayProgram)
            val oPosLoc = GLES20.glGetAttribLocation(overlayProgram, "aPosition")
            val oTexLoc = GLES20.glGetAttribLocation(overlayProgram, "aTexCoord")
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTextureId)
            if (uploadedOverlay !== overlay) {
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, overlay, 0)
                uploadedOverlay = overlay
            }
            GLES20.glUniform1i(
                GLES20.glGetUniformLocation(overlayProgram, "uTexture"), 0)
            GLES20.glEnableVertexAttribArray(oPosLoc)
            GLES20.glVertexAttribPointer(
                oPosLoc, 2, GLES20.GL_FLOAT, false, 0, quadCoords)
            GLES20.glEnableVertexAttribArray(oTexLoc)
            GLES20.glVertexAttribPointer(
                oTexLoc, 2, GLES20.GL_FLOAT, false, 0, overlayTexCoords)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(oPosLoc)
            GLES20.glDisableVertexAttribArray(oTexLoc)
            GLES20.glDisable(GLES20.GL_BLEND)
        }

        EGLExt.eglPresentationTimeANDROID(display, surface, presentationTimeNs)
        check(EGL14.eglSwapBuffers(display, surface)) {
            "eglSwapBuffers failed: 0x" + Integer.toHexString(EGL14.eglGetError())
        }
    }

    /** Release everything [prepare] created; safe after partial failure. */
    fun release() {
        try { decoderSurface?.release() } catch (_: Throwable) {}
        decoderSurface = null
        try { surfaceTexture?.release() } catch (_: Throwable) {}
        surfaceTexture = null
        try { callbackThread?.quitSafely() } catch (_: Throwable) {}
        callbackThread = null
        val display = eglDisplay
        if (display != null) {
            try {
                EGL14.eglMakeCurrent(
                    display, EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT,
                )
            } catch (_: Throwable) {}
            eglSurface?.let {
                try { EGL14.eglDestroySurface(display, it) } catch (_: Throwable) {}
            }
            eglContext?.let {
                try { EGL14.eglDestroyContext(display, it) } catch (_: Throwable) {}
            }
            try { EGL14.eglTerminate(display) } catch (_: Throwable) {}
        }
        eglSurface = null
        eglContext = null
        eglDisplay = null
    }

    private fun chooseConfig(display: EGLDisplay): EGLConfig {
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(
            EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, numConfigs, 0) &&
                numConfigs[0] > 0
        ) { "eglChooseConfig failed." }
        return configs[0]!!
    }

    private fun createExternalTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    private fun createOverlayTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR)
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR)
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    private fun buildProgram(vertexSource: String,
                             fragmentSource: String): Int {
        fun shader(type: Int, source: String): Int {
            val id = GLES20.glCreateShader(type)
            GLES20.glShaderSource(id, source)
            GLES20.glCompileShader(id)
            val status = IntArray(1)
            GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, status, 0)
            check(status[0] != 0) { "Shader compile: ${GLES20.glGetShaderInfoLog(id)}" }
            return id
        }
        val id = GLES20.glCreateProgram()
        GLES20.glAttachShader(id, shader(GLES20.GL_VERTEX_SHADER, vertexSource))
        GLES20.glAttachShader(id, shader(GLES20.GL_FRAGMENT_SHADER, fragmentSource))
        GLES20.glLinkProgram(id)
        val status = IntArray(1)
        GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, status, 0)
        check(status[0] != 0) { "Program link: ${GLES20.glGetProgramInfoLog(id)}" }
        return id
    }

    private fun floatBuffer(values: FloatArray): FloatBuffer = ByteBuffer
        .allocateDirect(values.size * 4).order(ByteOrder.nativeOrder())
        .asFloatBuffer().apply { put(values); position(0) }

    companion object {
        private const val FRAME_WAIT_TIMEOUT_MS = 5_000L
        private val QUAD = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """
        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES uTexture;
            uniform float uBrightness;
            uniform float uContrast;
            uniform float uSaturation;
            uniform float uTemperature;
            uniform float uGrayscale;
            void main() {
                vec4 c = texture2D(uTexture, vTexCoord);
                c.rgb += uBrightness;
                c.rgb = (c.rgb - 0.5) * uContrast + 0.5;
                float luma = dot(c.rgb, vec3(0.299, 0.587, 0.114));
                c.rgb = mix(vec3(luma), c.rgb, uSaturation);
                float grey = dot(c.rgb, vec3(0.299, 0.587, 0.114));
                c.rgb = mix(c.rgb, vec3(grey), uGrayscale);
                c.r += uTemperature * 0.15;
                c.b -= uTemperature * 0.15;
                gl_FragColor = vec4(clamp(c.rgb, 0.0, 1.0), c.a);
            }
        """
        private const val OVERLAY_VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = aTexCoord;
            }
        """
        private const val OVERLAY_FRAGMENT_SHADER = """
            precision mediump float;
            varying vec2 vTexCoord;
            uniform sampler2D uTexture;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """
    }
}

/** Internal control-flow signal for `isCancelled`; never escapes Transcode. */
private class TranscodeCancelledException : Exception("Export cancelled.")
