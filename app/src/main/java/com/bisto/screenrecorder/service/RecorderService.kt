package com.bisto.screenrecorder.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.bisto.screenrecorder.MainActivity
import com.bisto.screenrecorder.R
import com.bisto.screenrecorder.audio.PcmMuxerPipeline
import com.bisto.screenrecorder.core.AudioSource
import com.bisto.screenrecorder.core.BubbleConfig
import com.bisto.screenrecorder.core.BubbleEdge
import com.bisto.screenrecorder.core.BubbleMode
import com.bisto.screenrecorder.core.BubbleVisibilityState
import com.bisto.screenrecorder.core.BubbleWakeSource
import com.bisto.screenrecorder.core.CaptureScope
import com.bisto.screenrecorder.core.EncoderCapabilityQuery
import com.bisto.screenrecorder.core.CrashLog
import com.bisto.screenrecorder.core.Format
import com.bisto.screenrecorder.core.PausedFrameCounter
import com.bisto.screenrecorder.core.RecordingStats
import com.bisto.screenrecorder.core.Quality
import com.bisto.screenrecorder.core.RecorderPhase
import com.bisto.screenrecorder.core.RecorderState
import com.bisto.screenrecorder.core.RecordingSettings
import com.bisto.screenrecorder.core.Resolution
import com.bisto.screenrecorder.library.RecordingsRepository
import com.bisto.screenrecorder.core.BookmarkStore
import com.bisto.screenrecorder.overlay.DrawingOverlay
import com.bisto.screenrecorder.overlay.FacecamOverlay
import com.bisto.screenrecorder.overlay.OverlayController
import com.bisto.screenrecorder.overlay.WatermarkOverlay
import com.bisto.screenrecorder.core.ShakeWatcher
import com.bisto.screenrecorder.core.WatermarkPosition
import com.bisto.screenrecorder.core.ChapterHeuristic
import com.bisto.screenrecorder.core.EnergySample
import com.bisto.screenrecorder.core.SmartMeta
import com.bisto.screenrecorder.core.SmartStore
import com.bisto.screenrecorder.core.SmartText
import com.bisto.screenrecorder.core.TranscriptSegment
import com.bisto.screenrecorder.overlay.CaptionOverlay
import com.bisto.screenrecorder.speech.LiveCaptions
import com.bisto.screenrecorder.video.FrameTee
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Owns one recording session.
 *
 * Consent flow: MainActivity shows the system MediaProjection dialog; only
 * on approval does it start this service with the result token. The service
 * immediately goes foreground with a persistent notification (Pause/Stop),
 * then creates the projection. Recording is therefore always visible and
 * always user-approved; there is no background/hidden start path.
 *
 * Two encode paths:
 *  - NONE / MICROPHONE audio  -> MediaRecorder (H.264 + AAC, MP4)
 *  - INTERNAL / BOTH audio    -> PcmMuxerPipeline (MediaCodec + MediaMuxer,
 *                                playback capture mixed in Rust)
 */
class RecorderService : Service() {

    companion object {
        private const val TAG = "RecorderService"
        private const val CHANNEL_ID = "recording"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.bisto.screenrecorder.START"
        const val ACTION_PAUSE = "com.bisto.screenrecorder.PAUSE"
        const val ACTION_RESUME = "com.bisto.screenrecorder.RESUME"
        const val ACTION_STOP = "com.bisto.screenrecorder.STOP"
        const val ACTION_TOGGLE_PAUSE = "com.bisto.screenrecorder.TOGGLE_PAUSE"
        const val ACTION_SCREENSHOT = "com.bisto.screenrecorder.SCREENSHOT"
        const val ACTION_BOOKMARK = "com.bisto.screenrecorder.BOOKMARK"
        /** Wake a dot/hidden bubble (notification "Show controls", QS tile). */
        const val ACTION_SHOW_CONTROLS = "com.bisto.screenrecorder.SHOW_CONTROLS"

        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        const val EXTRA_AUDIO = "audio"
        const val EXTRA_RESOLUTION = "resolution"
        const val EXTRA_FPS = "fps"
        const val EXTRA_QUALITY = "quality"
        const val EXTRA_COUNTDOWN = "countdown"
        const val EXTRA_OVERLAY = "overlay"
        const val EXTRA_FACECAM = "facecam"
        const val EXTRA_MIC_GAIN = "micGain"
        const val EXTRA_INTERNAL_GAIN = "internalGain"
        const val EXTRA_TOUCH = "touch"
        const val EXTRA_WATERMARK = "watermark"
        const val EXTRA_WATERMARK_TEXT = "watermarkText"
        const val EXTRA_WATERMARK_POS = "watermarkPos"
        const val EXTRA_WATERMARK_SIZE = "watermarkSize"
        const val EXTRA_WATERMARK_OPACITY = "watermarkOpacity"
        const val EXTRA_NS = "noiseSuppression"
        const val EXTRA_AEC = "echoCancellation"
        const val EXTRA_SAMPLE_RATE = "sampleRate"
        const val EXTRA_AUDIO_BITRATE = "audioBitrate"
        const val EXTRA_AUDIO_CHANNELS = "audioChannels"
        const val EXTRA_STOP_AFTER = "stopAfterMin"
        const val EXTRA_SHAKE = "shakeToStop"
        const val EXTRA_CAPTIONS = "captions"
        const val EXTRA_CAPTION_OVERLAY = "captionOverlay"
        const val EXTRA_CAPTION_LANGUAGE = "captionLanguage"
        const val EXTRA_SMART = "smartAnalysis"
        const val EXTRA_CAPTURE_SCOPE = "captureScope"
        const val EXTRA_BUBBLE_MODE = "bubbleMode"
        const val EXTRA_BUBBLE_IDLE = "bubbleIdleSeconds"
        const val EXTRA_BUBBLE_EDGE = "bubbleEdge"
        const val EXTRA_BUBBLE_SIZE = "bubbleSizeDp"
        const val EXTRA_BUBBLE_OPACITY = "bubbleOpacity"
        const val EXTRA_BUBBLE_COLOR = "bubbleColorArgb"
        const val EXTRA_BUBBLE_BUTTONS = "bubbleButtons"
        const val EXTRA_BUBBLE_SHAKE_WAKE = "bubbleShakeWake"

        fun startIntent(
            context: Context,
            resultCode: Int,
            resultData: Intent,
            settings: RecordingSettings,
        ): Intent = Intent(context, RecorderService::class.java).apply {
            action = ACTION_START
            putExtra(EXTRA_RESULT_CODE, resultCode)
            putExtra(EXTRA_RESULT_DATA, resultData)
            putExtra(EXTRA_AUDIO, settings.audioSource.name)
            putExtra(EXTRA_RESOLUTION, settings.resolution.name)
            putExtra(EXTRA_FPS, settings.fps)
            putExtra(EXTRA_QUALITY, settings.quality.name)
            putExtra(EXTRA_COUNTDOWN, settings.countdownSec)
            putExtra(EXTRA_OVERLAY, settings.overlayEnabled)
            putExtra(EXTRA_FACECAM, settings.facecamEnabled)
            putExtra(EXTRA_MIC_GAIN, settings.micGain)
            putExtra(EXTRA_INTERNAL_GAIN, settings.internalGain)
            putExtra(EXTRA_TOUCH, settings.touchIndicatorEnabled)
            putExtra(EXTRA_WATERMARK, settings.watermarkEnabled)
            putExtra(EXTRA_WATERMARK_TEXT, settings.watermarkText)
            putExtra(EXTRA_WATERMARK_POS, settings.watermarkPosition.name)
            putExtra(EXTRA_WATERMARK_SIZE, settings.watermarkSizeSp)
            putExtra(EXTRA_WATERMARK_OPACITY, settings.watermarkOpacity)
            putExtra(EXTRA_NS, settings.noiseSuppression)
            putExtra(EXTRA_AEC, settings.echoCancellation)
            putExtra(EXTRA_SAMPLE_RATE, settings.audioSampleRate)
            putExtra(EXTRA_AUDIO_BITRATE, settings.audioBitrate)
            putExtra(EXTRA_AUDIO_CHANNELS, settings.audioChannels)
            putExtra(EXTRA_STOP_AFTER, settings.stopAfterMin)
            putExtra(EXTRA_SHAKE, settings.shakeToStop)
            putExtra(EXTRA_CAPTIONS, settings.captionsEnabled)
            putExtra(EXTRA_CAPTION_OVERLAY, settings.captionOverlay)
            putExtra(EXTRA_CAPTION_LANGUAGE, settings.captionLanguage)
            putExtra(EXTRA_SMART, settings.smartAnalysis)
            putExtra(EXTRA_CAPTURE_SCOPE, settings.captureScope.name)
            putExtra(EXTRA_BUBBLE_MODE, settings.bubbleMode.name)
            putExtra(EXTRA_BUBBLE_IDLE, settings.bubbleIdleSeconds)
            putExtra(EXTRA_BUBBLE_EDGE, settings.bubbleEdge.name)
            putExtra(EXTRA_BUBBLE_SIZE, settings.bubbleSizeDp)
            putExtra(EXTRA_BUBBLE_OPACITY, settings.bubbleOpacity)
            putExtra(EXTRA_BUBBLE_COLOR, settings.bubbleColorArgb)
            putExtra(EXTRA_BUBBLE_BUTTONS, BubbleConfig.encodeButtons(settings.bubbleButtons))
            putExtra(EXTRA_BUBBLE_SHAKE_WAKE, settings.bubbleShakeWake)
        }

        fun actionIntent(context: Context, action: String): Intent =
            Intent(context, RecorderService::class.java).setAction(action)
    }

    private var settings: RecordingSettings = RecordingSettings()
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var mediaRecorder: MediaRecorder? = null
    private var pipeline: PcmMuxerPipeline? = null
    private var overlay: OverlayController? = null
    /** Last bubble state reported by the overlay; drives notification actions. */
    @Volatile private var bubbleState: BubbleVisibilityState =
        BubbleVisibilityState.HIDDEN
    private var drawing: DrawingOverlay? = null
    private var facecam: FacecamOverlay? = null
    private var frameTee: FrameTee? = null
    private var lastFramesForwarded: Long = 0L
    /** Frames forwarded while paused, excluded from [RecordingStats]. */
    private val pausedFrames = PausedFrameCounter()
    private var watermark: WatermarkOverlay? = null
    private var shakeWatcher: ShakeWatcher? = null
    private var liveCaptions: LiveCaptions? = null
    private var captionOverlay: CaptionOverlay? = null
    private val captionSegments =
        java.util.Collections.synchronizedList(mutableListOf<TranscriptSegment>())
    private val energySamples =
        java.util.Collections.synchronizedList(mutableListOf<EnergySample>())
    private var wakeLock: PowerManager.WakeLock? = null

    private var outputUri: Uri? = null
    private var outputName: String = ""
    private var outputFd: ParcelFileDescriptor? = null

    @Volatile private var sessionActive = false
    @Volatile private var paused = false
    @Volatile private var recordingStartedAtMs = 0L
    @Volatile private var pausedAccumulatedMs = 0L
    @Volatile private var pauseStartedAtMs = 0L
    @Volatile private var countdownCancelled = false
    private var timerThread: Thread? = null

    // Single-app (partial screen sharing) state, API 34+ callbacks below.
    @Volatile private var capturedContentVisible = true
    @Volatile private var lastCapturedWidth = 0
    @Volatile private var lastCapturedHeight = 0
    @Volatile private var lastScopeToastAtMs = 0L

    private val projectionCallback = object : MediaProjection.Callback() {
        /**
         * The captured app window changed size (rotation, split-screen,
         * fold). The encoder size is fixed for the session — resizing an
         * H.264 encoder mid-stream would corrupt the MP4 — so we only note
         * it: Android scales/letterboxes the new content into the existing
         * virtual display. The next recording picks the new size up.
         * (Method added in API 34; never invoked below that.)
         */
        override fun onCapturedContentResize(width: Int, height: Int) {
            if (width == lastCapturedWidth && height == lastCapturedHeight) return
            lastCapturedWidth = width
            lastCapturedHeight = height
            Log.i(TAG, "Captured content resized to ${width}x$height " +
                "(encoder size unchanged for this session)")
            CrashLog.logMessage("onCapturedContentResize",
                "${width}x$height scope=${settings.captureScope}", settingsSummary())
            if (sessionActive && settings.captureScope == CaptureScope.SINGLE_APP) {
                scopeToast("Captured app resized — recording continues " +
                    "at the original size")
            }
        }

        /**
         * The captured app went to background / came back (single-app
         * capture). We deliberately do NOT auto-pause: the user may return
         * in a second, and pausing would desync the audio timeline. Frames
         * may freeze or go black while hidden; we log + hint instead.
         * (Method added in API 34; never invoked below that.)
         */
        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            capturedContentVisible = isVisible
            Log.i(TAG, "Captured content visible=$isVisible " +
                "scope=${settings.captureScope}")
            CrashLog.logMessage("onCapturedContentVisibilityChanged",
                "visible=$isVisible", settingsSummary())
            if (sessionActive && settings.captureScope == CaptureScope.SINGLE_APP) {
                scopeToast(
                    if (isVisible) "Captured app is back — recording it again"
                    else "Captured app hidden — recording continues; " +
                        "bring it back or tap Stop")
            }
        }

        override fun onStop() {
            // System revoked the projection (user stopped it from system UI,
            // another capture started, etc.) — finalise what we have.
            Log.i(TAG, "MediaProjection stopped by system")
            if (sessionActive) {
                stopRecording(reason = "Screen capture was stopped by the system")
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            handleStartCommand(intent)
        } catch (t: Throwable) {
            // Never let a start-path exception crash the app: surface it.
            CrashLog.logError("RecorderService.onStartCommand(${intent?.action})", t, settingsSummary())
            if (intent?.action == ACTION_START || sessionActive) {
                fail("Recording could not start: ${t.message ?: t.javaClass.simpleName}")
            }
        }
        return START_NOT_STICKY
    }

    private fun handleStartCommand(intent: Intent?) {
        when (intent?.action) {
            ACTION_START -> {
                if (sessionActive) {
                    Log.w(TAG, "START while already recording; ignoring")
                } else {
                    startSession(intent)
                }
            }
            ACTION_PAUSE -> pauseRecording()
            ACTION_RESUME -> resumeRecording()
            ACTION_TOGGLE_PAUSE -> if (paused) resumeRecording() else pauseRecording()
            ACTION_SCREENSHOT -> takeScreenshot()
            ACTION_BOOKMARK -> addBookmark()
            ACTION_SHOW_CONTROLS -> showControls()
            ACTION_STOP -> {
                if (RecorderState.state.value.phase == RecorderPhase.COUNTDOWN) {
                    countdownCancelled = true
                    sessionActive = false
                    cleanupSession(deleteOutput = true)
                    RecorderState.reset()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    stopRecording()
                }
            }
        }
    }

    override fun onDestroy() {
        if (sessionActive) {
            // Service is going away (e.g. system kill): best-effort finalise.
            try {
                stopRecording()
            } catch (t: Throwable) {
                Log.e(TAG, "stop on destroy failed", t)
            }
        }
        overlay?.hide()
        try { drawing?.hide() } catch (_: Throwable) {}
        try { facecam?.hide() } catch (_: Throwable) {}
        try { watermark?.hide() } catch (_: Throwable) {}
        try { shakeWatcher?.stop() } catch (_: Throwable) {}
        releaseWakeLock()
        super.onDestroy()
    }

    // ---------------- session lifecycle ----------------

    private fun startSession(intent: Intent) {
        settings = RecordingSettings(
            audioSource = enumOr(EXTRA_AUDIO, intent, AudioSource.NONE),
            resolution = enumOr(EXTRA_RESOLUTION, intent, Resolution.P1080),
            fps = intent.getIntExtra(EXTRA_FPS, 30),
            quality = enumOr(EXTRA_QUALITY, intent, Quality.BALANCED),
            countdownSec = intent.getIntExtra(EXTRA_COUNTDOWN, 0),
            overlayEnabled = intent.getBooleanExtra(EXTRA_OVERLAY, true),
            facecamEnabled = intent.getBooleanExtra(EXTRA_FACECAM, false),
            micGain = intent.getFloatExtra(EXTRA_MIC_GAIN, 1f),
            internalGain = intent.getFloatExtra(EXTRA_INTERNAL_GAIN, 1f),
            touchIndicatorEnabled = intent.getBooleanExtra(EXTRA_TOUCH, false),
            watermarkEnabled = intent.getBooleanExtra(EXTRA_WATERMARK, false),
            watermarkText = intent.getStringExtra(EXTRA_WATERMARK_TEXT) ?: "Leklaro",
            watermarkPosition = enumOr(EXTRA_WATERMARK_POS, intent, WatermarkPosition.BOTTOM_RIGHT),
            watermarkSizeSp = intent.getFloatExtra(EXTRA_WATERMARK_SIZE, 16f),
            watermarkOpacity = intent.getFloatExtra(EXTRA_WATERMARK_OPACITY, 0.85f),
            noiseSuppression = intent.getBooleanExtra(EXTRA_NS, false),
            echoCancellation = intent.getBooleanExtra(EXTRA_AEC, false),
            audioSampleRate = intent.getIntExtra(EXTRA_SAMPLE_RATE, 44_100),
            audioBitrate = intent.getIntExtra(EXTRA_AUDIO_BITRATE, 128_000),
            audioChannels = intent.getIntExtra(EXTRA_AUDIO_CHANNELS, 2),
            stopAfterMin = intent.getIntExtra(EXTRA_STOP_AFTER, 0),
            shakeToStop = intent.getBooleanExtra(EXTRA_SHAKE, false),
            captionsEnabled = intent.getBooleanExtra(EXTRA_CAPTIONS, false),
            captionOverlay = intent.getBooleanExtra(EXTRA_CAPTION_OVERLAY, true),
            captionLanguage = intent.getStringExtra(EXTRA_CAPTION_LANGUAGE) ?: "",
            smartAnalysis = intent.getBooleanExtra(EXTRA_SMART, true),
            captureScope = enumOr(EXTRA_CAPTURE_SCOPE, intent, CaptureScope.ENTIRE_SCREEN),
            bubbleMode = enumOr(EXTRA_BUBBLE_MODE, intent, BubbleMode.AUTO_HIDE),
            bubbleIdleSeconds = intent.getIntExtra(
                EXTRA_BUBBLE_IDLE, BubbleConfig.DEFAULT_IDLE_SECONDS),
            bubbleEdge = enumOr(EXTRA_BUBBLE_EDGE, intent, BubbleEdge.RIGHT),
            bubbleSizeDp = intent.getIntExtra(EXTRA_BUBBLE_SIZE, BubbleConfig.DEFAULT_SIZE_DP),
            bubbleOpacity = intent.getFloatExtra(
                EXTRA_BUBBLE_OPACITY, BubbleConfig.DEFAULT_OPACITY),
            bubbleColorArgb = intent.getIntExtra(
                EXTRA_BUBBLE_COLOR, BubbleConfig.DEFAULT_COLOR_ARGB),
            bubbleButtons = BubbleConfig.parseButtons(
                intent.getStringExtra(EXTRA_BUBBLE_BUTTONS)),
            bubbleShakeWake = intent.getBooleanExtra(EXTRA_BUBBLE_SHAKE_WAKE, false),
        )
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (resultData == null) {
            fail("Missing screen-capture consent result")
            return
        }

        sessionActive = true
        paused = false
        pausedAccumulatedMs = 0
        pausedFrames.reset()
        countdownCancelled = false
        RecorderState.update {
            it.copy(
                phase = if (settings.countdownSec > 0) RecorderPhase.COUNTDOWN
                else RecorderPhase.RECORDING,
                elapsedMs = 0,
                countdownLeftSec = settings.countdownSec,
                audioSource = settings.audioSource,
                touchIndicatorEnabled = settings.touchIndicatorEnabled,
                errorMessage = null,
            )
        }

        createNotificationChannel()
        try {
            startForegroundWithTypes()
        } catch (t: Throwable) {
            // Android 14+ throws SecurityException here if the FGS type does
            // not match manifest/permissions. Surface, don't crash.
            fail("Could not start recording service: ${t.message}", t)
            return
        }

        val manager = getSystemService(MediaProjectionManager::class.java)
        projection = try {
            manager.getMediaProjection(resultCode, resultData)
        } catch (t: Throwable) {
            fail("Could not start screen capture: ${t.message}", t)
            return
        }
        if (projection == null) {
            fail("Screen capture consent was not accepted by Android. Please try again.")
            return
        }
        // Required before createVirtualDisplay on API 34+; explicit main
        // handler so onStop is delivered predictably.
        try {
            projection!!.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
        } catch (t: Throwable) {
            fail("Could not register screen-capture callback: ${t.message}", t)
            return
        }

        // Bubble visibility (1.5.0): overlayEnabled is the master switch;
        // bubbleMode decides ALWAYS pill / AUTO_HIDE edge dot / HIDDEN (no
        // window at all while recording). The controller exists in HIDDEN
        // mode too so notification/QS/shake can wake it temporarily.
        bubbleState = BubbleVisibilityState.HIDDEN
        if (settings.overlayEnabled) {
            overlay = OverlayController(
                context = this,
                onPauseResume = {
                    startService(actionIntent(this, ACTION_TOGGLE_PAUSE))
                },
                onStop = { startService(actionIntent(this, ACTION_STOP)) },
                onDraw = {
                    try { drawing?.setDrawingActive(!(drawing?.isActive ?: false)) }
                    catch (t: Throwable) { CrashLog.logError("Drawing toggle", t, settingsSummary()) }
                },
                onScreenshot = { takeScreenshot() },
                onBookmark = { addBookmark() },
                onFacecam = { toggleFacecam() },
                config = BubbleConfig.fromSettings(settings),
                onVisibilityChanged = { state ->
                    bubbleState = state
                    // Swap Shot/Mark <-> "Show controls" as the bubble
                    // hides/wakes. Guarded inside updateNotification.
                    updateNotification()
                },
            ).also {
                try { it.show(countdown = settings.countdownSec > 0) } catch (t: Throwable) {
                    // Overlay is optional; never let it kill a recording.
                    CrashLog.logError("Overlay show", t, settingsSummary())
                }
            }
        }
        // The visibility callback fires during show() before `overlay` is
        // assigned; refresh once so "Show controls" is present from the
        // first notification in AUTO_HIDE/HIDDEN.
        updateNotification()
        // Drawing/facecam are independent of the bubble: hiding the bubble
        // (or turning the overlay toggle off) must not take them away.
        // Both still need the draw-over-apps permission; their show()
        // guards that. The drawing canvas is transparent + non-touchable
        // until activated from the bubble.
        try {
            drawing = DrawingOverlay(this).also { it.show() }
        } catch (t: Throwable) {
            CrashLog.logError("DrawingOverlay show", t, settingsSummary())
        }
        if (settings.facecamEnabled) {
            try {
                facecam = FacecamOverlay(this).also { it.show() }
            } catch (t: Throwable) {
                CrashLog.logError("FacecamOverlay show", t, settingsSummary())
            }
        }
        if (settings.watermarkEnabled && settings.watermarkText.isNotBlank()) {
            try {
                watermark = WatermarkOverlay(this).also {
                    it.show(
                        settings.watermarkText,
                        WatermarkOverlay.Position.valueOf(settings.watermarkPosition.name),
                        settings.watermarkSizeSp,
                        settings.watermarkOpacity,
                    )
                }
            } catch (t: Throwable) {
                CrashLog.logError("WatermarkOverlay show", t, settingsSummary())
            }
        }
        // Shake watcher runs for shake-to-stop and/or shake-to-wake.
        // Precedence: if the bubble is dot/hidden and shake-to-wake is on,
        // the shake wakes it (no toast — a toast would land in the video);
        // only a shake while the bubble is visible (or wake disabled)
        // falls through to shake-to-stop.
        val shakeWakeArmed = settings.bubbleShakeWake && settings.overlayEnabled &&
            settings.bubbleMode != BubbleMode.ALWAYS
        if (settings.shakeToStop || shakeWakeArmed) {
            try {
                shakeWatcher = ShakeWatcher(this) {
                    val woke = try { overlay?.onShake() == true }
                    catch (t: Throwable) {
                        CrashLog.logError("Shake wake", t, settingsSummary())
                        false
                    }
                    if (!woke && settings.shakeToStop) {
                        toast("Shake detected — stopping recording")
                        thread(name = "leklaro-shake-stop") { stopRecording() }
                    }
                }.also { it.start() }
            } catch (t: Throwable) {
                CrashLog.logError("ShakeWatcher start", t, settingsSummary())
            }
        }
        try { acquireWakeLock() } catch (t: Throwable) {
            CrashLog.logError("WakeLock acquire", t, settingsSummary())
        }

        // Countdown runs off the main thread; encoding starts afterwards.
        thread(name = "leklaro-countdown") {
            var left = settings.countdownSec
            while (left > 0 && !countdownCancelled) {
                RecorderState.update { it.copy(countdownLeftSec = left) }
                overlay?.update(0, false, countdownLeftSec = left)
                updateNotification()
                try {
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                    return@thread
                }
                left--
            }
            if (countdownCancelled || !sessionActive) return@thread
            RecorderState.update {
                it.copy(phase = RecorderPhase.RECORDING, countdownLeftSec = 0)
            }
            try {
                beginEncodingWithFallback()
                if (!sessionActive) return@thread
                recordingStartedAtMs = SystemClock.elapsedRealtime()
                // AUTO_HIDE: dot -> pill briefly, then idle back to dot.
                // HIDDEN: stays gone. No-op when there was no countdown.
                overlay?.onRecordingStarted()
                captionSegments.clear()
                energySamples.clear()
                startCaptionsIfEnabled()
                startTimer()
                updateNotification()
            } catch (t: Throwable) {
                Log.e(TAG, "beginEncoding failed", t)
                fail(
                    "Recording failed to start: ${t.message ?: t.javaClass.simpleName}. " +
                        "Try 720p / 30 fps or a different audio source. " +
                        "Details are in Settings → Diagnostics.",
                    t,
                )
            }
        }
    }

    /**
     * Encoder fallback ladder: requested -> same res @60 -> 1080p60 ->
     * 1080p30 -> 720p30 -> 480p30 (see RecordingSettings.fallbackLadder),
     * always preserving the audio source/settings.
     *
     * Two layers:
     *  1. Pre-flight: rungs the AVC encoder declares unsupported (size /
     *     frame-rate / performance points) are skipped before any virtual
     *     display exists — important on Android 14+, where a projection
     *     consent allows only one virtual display, so a retry after display
     *     creation may be refused by the platform.
     *  2. Retry: if prepare()/configure() still throws (declared support
     *     is not a guarantee), step down and try again.
     */
    private fun beginEncodingWithFallback() {
        val requested = settings
        val metrics = displayMetrics()
        val capability = EncoderCapabilityQuery.queryAvc()
        var rungs = RecordingSettings.fallbackLadder(
            requested.resolution, requested.fps)
        if (capability != null) {
            val supported = rungs.filter { (res, fps) ->
                val (w, h) = requested.copy(resolution = res)
                    .encodeSize(metrics.widthPixels, metrics.heightPixels)
                capability.supports(w, h, fps).supported
            }
            // Never filter to nothing: the smallest rung is the last resort
            // even if the encoder claims not to support it.
            if (supported.isNotEmpty()) rungs = supported
            if (rungs.first() != (requested.resolution to requested.fps)) {
                val (w, h) = requested.encodeSize(
                    metrics.widthPixels, metrics.heightPixels)
                val reason = capability.supports(w, h, requested.fps).reason
                Log.w(TAG, "Requested ${requested.resolution}/${requested.fps}fps " +
                    "unsupported ($reason); stepping down to ${rungs.first()}")
                CrashLog.logMessage("Encoder capability step-down",
                    "requested=${requested.resolution}/${requested.fps}fps " +
                        "reason=$reason using=${rungs.first()}",
                    settingsSummary())
                toast("Encoder can't do ${requested.resolution.label} " +
                    "${requested.fps} fps — recording at " +
                    "${rungs.first().first.label} ${rungs.first().second} fps")
            }
        }

        var lastError: Throwable? = null
        for ((index, rung) in rungs.withIndex()) {
            settings = requested.copy(
                resolution = rung.first,
                fps = rung.second,
                // Keep the user's quality on early rungs; the safe rungs
                // also drop to BALANCED bitrate like the old 720p retry.
                quality = if (index == 0 || rung.second > 30) requested.quality
                else Quality.BALANCED,
            )
            try {
                beginEncoding()
                if (index > 0) {
                    toast("Recording at ${rung.first.label} ${rung.second} fps " +
                        "(encoder rejected the higher setting)")
                }
                return
            } catch (t: Throwable) {
                lastError = t
                CrashLog.logError(
                    "beginEncoding rung ${rung.first}/${rung.second}fps",
                    t, settingsSummary())
                releaseEncoders()
                cleanupOutputOnly()
                if (!sessionActive) throw t
            }
        }
        throw lastError ?: IllegalStateException("No encoder configuration worked")
    }

    @Synchronized
    private fun beginEncoding() {
        val proj = projection ?: throw IllegalStateException("No MediaProjection")
        val metrics = displayMetrics()
        val (width, height) = settings.encodeSize(metrics.widthPixels, metrics.heightPixels)
        val bitrate = settings.videoBitrate(width, height)

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        outputName = "Leklaro_$stamp.mp4"
        val repository = RecordingsRepository(this)
        outputUri = repository.createPendingRecording(outputName)
            ?: throw IllegalStateException("Could not create output file in Movies/ScreenRecorder")
        outputFd = contentResolver.openFileDescriptor(outputUri!!, "w")
            ?: throw IllegalStateException("Could not open output file")

        val surface = when (settings.audioSource) {
            AudioSource.NONE, AudioSource.MICROPHONE -> {
                mediaRecorder = buildMediaRecorder(width, height, bitrate)
                mediaRecorder!!.surface
            }
            AudioSource.INTERNAL, AudioSource.BOTH -> {
                pipeline = PcmMuxerPipeline(
                    settings = settings,
                    projection = proj,
                    width = width,
                    height = height,
                    videoBitrate = bitrate,
                    outputFd = outputFd!!.fileDescriptor,
                    onError = { message ->
                        Log.e(TAG, message)
                        CrashLog.logMessage("PcmMuxerPipeline", message, settingsSummary())
                        // Called from encoder threads: stop on a fresh
                        // thread so pipeline.stop() never joins itself.
                        thread(name = "leklaro-stop-on-error") {
                            stopRecording(reason = message)
                        }
                    },
                    onEnergy = if (settings.smartAnalysis) { rms: Float ->
                        if (energySamples.size < 20_000) {
                            energySamples += EnergySample(elapsedMs(), rms)
                        }
                    } else null,
                ).also { it.prepare() }
                pipeline!!.inputSurface
                    ?: throw IllegalStateException("Encoder surface unavailable")
            }
        }

        // GL tee so screenshots can read back a frame (Android 14+ allows
        // only one VirtualDisplay per consent). Fall back to direct
        // capture if GL fails — recording must never depend on the tee.
        val captureSurface = try {
            FrameTee(width, height, surface) { message ->
                CrashLog.logMessage("FrameTee", message, settingsSummary())
            }.also { it.start() }.let { tee ->
                frameTee = tee
                tee.inputSurface ?: surface
            }
        } catch (t: Throwable) {
            CrashLog.logError("FrameTee start (direct capture fallback)", t, settingsSummary())
            frameTee = null
            surface
        }
        virtualDisplay = proj.createVirtualDisplay(
            "LeklaroRecorder",
            width, height, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            captureSurface, null, null
        ) ?: throw IllegalStateException("Could not create virtual display")

        // Start encoders after the display exists so first frames aren't lost.
        mediaRecorder?.start()
        pipeline?.start()
        Log.i(TAG, "Recording ${width}x$height @${settings.fps}fps " +
            "${settings.audioSource} scope=${settings.captureScope} -> $outputName")
    }

    private fun buildMediaRecorder(width: Int, height: Int, bitrate: Int): MediaRecorder {
        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            @Suppress("DEPRECATION") MediaRecorder()
        }
        recorder.apply {
            if (settings.audioSource == AudioSource.MICROPHONE) {
                // VOICE_COMMUNICATION enables platform noise suppression /
                // echo cancellation on most devices (V3 advanced audio).
                setAudioSource(
                    if (settings.noiseSuppression || settings.echoCancellation)
                        MediaRecorder.AudioSource.VOICE_COMMUNICATION
                    else MediaRecorder.AudioSource.MIC)
            }
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setOutputFile(outputFd!!.fileDescriptor)
            setVideoSize(width, height)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            setVideoEncodingBitRate(bitrate)
            setVideoFrameRate(settings.fps)
            if (settings.audioSource == AudioSource.MICROPHONE) {
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioEncodingBitRate(settings.audioBitrate)
                setAudioSamplingRate(settings.audioSampleRate)
                setAudioChannels(settings.audioChannels.coerceIn(1, 2))
            }
            setOrientationHint(currentOrientationHint())
            prepare()
        }
        return recorder
    }

    private fun pauseRecording() {
        if (!sessionActive || paused) return
        if (RecorderState.state.value.phase != RecorderPhase.RECORDING) return
        try {
            mediaRecorder?.pause()
            pipeline?.pause()
        } catch (t: Throwable) {
            CrashLog.logError("pause", t, settingsSummary())
            return
        }
        paused = true
        pausedFrames.onPause(frameTee?.framesForwarded ?: 0L)
        try { liveCaptions?.pause() } catch (_: Throwable) {}
        pauseStartedAtMs = SystemClock.elapsedRealtime()
        RecorderState.update { it.copy(phase = RecorderPhase.PAUSED) }
        updateNotification()
        overlay?.update(elapsedMs(), isPaused = true)
    }

    private fun resumeRecording() {
        if (!sessionActive || !paused) return
        try {
            mediaRecorder?.resume()
            pipeline?.resume()
        } catch (t: Throwable) {
            CrashLog.logError("resume", t, settingsSummary())
            return
        }
        pausedAccumulatedMs += SystemClock.elapsedRealtime() - pauseStartedAtMs
        pausedFrames.onResume(frameTee?.framesForwarded ?: 0L)
        paused = false
        try { liveCaptions?.resume() } catch (_: Throwable) {}
        RecorderState.update { it.copy(phase = RecorderPhase.RECORDING) }
        updateNotification()
    }

    @Synchronized
    private fun stopRecording(reason: String? = null) {
        if (!sessionActive) return
        sessionActive = false
        RecorderState.update { it.copy(phase = RecorderPhase.STOPPING) }

        var success = false
        try {
            mediaRecorder?.let { recorder ->
                try {
                    recorder.stop()
                    success = true
                } catch (t: Throwable) {
                    // Too-short recordings throw here; file is unusable.
                    Log.w(TAG, "MediaRecorder.stop failed (too short?)", t)
                }
            }
            pipeline?.let { success = it.stop() || success }
        } finally {
            lastFramesForwarded = pausedFrames.effectiveFrames(
                frameTee?.framesForwarded ?: 0L)
            try { frameTee?.stop() } catch (_: Throwable) {}
            frameTee = null
            mediaRecorder?.release()
            mediaRecorder = null
            pipeline = null
        }

        val uri = outputUri
        val name = outputName
        val finalDurationMs = elapsedMs()
        val segmentsSnapshot = synchronized(captionSegments) { captionSegments.toList() }
        val energySnapshot = synchronized(energySamples) { energySamples.toList() }
        try { liveCaptions?.stop() } catch (_: Throwable) {}
        liveCaptions = null
        try { captionOverlay?.hide() } catch (_: Throwable) {}
        captionOverlay = null
        cleanupSession(deleteOutput = !success)

        if (success && uri != null) {
            try {
                RecordingsRepository(this).publishRecording(uri)
            } catch (t: Throwable) {
                CrashLog.logError("publishRecording", t, settingsSummary())
            }
            RecorderState.update {
                it.copy(
                    phase = RecorderPhase.IDLE,
                    elapsedMs = 0,
                    lastSavedUri = uri,
                    lastSavedName = name,
                    lastStats = RecordingStats(
                        finalDurationMs, lastFramesForwarded, settings.fps),
                    errorMessage = reason,
                )
            }
            saveSmartSidecars(name, segmentsSnapshot, energySnapshot, finalDurationMs)
            toast("Saved $name to Movies/ScreenRecorder")
        } else {
            RecorderState.update {
                it.copy(
                    phase = RecorderPhase.ERROR,
                    elapsedMs = 0,
                    errorMessage = reason
                        ?: "Recording was too short or failed; nothing was saved.",
                )
            }
            toast("Recording failed — nothing saved")
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---------------- V2 creator tools ----------------

    /**
     * Notification "Show controls" / QS tile: wake a dot/hidden bubble.
     * Runs on the main thread (onStartCommand), as wake() requires.
     */
    private fun showControls() {
        if (!sessionActive) return
        val controller = overlay
        if (controller == null) {
            toast("Floating controls are off — use the notification or open Leklaro Recorder")
            return
        }
        try {
            controller.wake(BubbleWakeSource.NOTIFICATION)
            if (!controller.isShowing) {
                // Wake may report success in the state machine while
                // nothing actually attached (overlay permission missing
                // or addView failed) — say so instead of doing nothing.
                if (!OverlayController.canDraw(this)) {
                    toast("Allow “display over other apps” to show floating controls")
                } else {
                    toast("Floating controls could not be shown — " +
                        "use the notification Pause/Stop actions")
                }
            }
        } catch (t: Throwable) {
            CrashLog.logError("Show controls", t, settingsSummary())
        }
        updateNotification()
    }

    private fun toggleFacecam() {
        try {
            if (facecam?.isShowing == true) {
                facecam?.hide()
                facecam = null
            } else {
                facecam = FacecamOverlay(this).also { it.show() }
            }
        } catch (t: Throwable) {
            CrashLog.logError("Facecam toggle", t, settingsSummary())
            toast("Facecam unavailable: ${t.message}")
        }
    }

    private fun addBookmark() {
        if (!sessionActive) return
        val at = elapsedMs()
        try {
            BookmarkStore.add(this, outputName, at)
            toast("🔖 Bookmark at ${Format.duration(at)}")
        } catch (t: Throwable) {
            CrashLog.logError("Bookmark add", t, settingsSummary())
        }
    }

    private fun takeScreenshot() {
        if (!sessionActive) return
        val tee = frameTee
        if (tee == null) {
            toast("Screenshot unavailable on this device (direct capture mode)")
            return
        }
        try {
            tee.requestScreenshot { bitmap ->
                if (bitmap == null) {
                    toast("Screenshot failed")
                    return@requestScreenshot
                }
                thread(name = "leklaro-screenshot-save") {
                    try {
                        val name = saveScreenshot(bitmap)
                        toast("📷 Saved $name to Pictures/ScreenRecorder")
                    } catch (t: Throwable) {
                        CrashLog.logError("Screenshot save", t, settingsSummary())
                        toast("Screenshot failed: ${t.message}")
                    } finally {
                        try { bitmap.recycle() } catch (_: Throwable) {}
                    }
                }
            }
        } catch (t: Throwable) {
            CrashLog.logError("Screenshot request", t, settingsSummary())
            toast("Screenshot failed: ${t.message}")
        }
    }

    private fun saveScreenshot(bitmap: android.graphics.Bitmap): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "Leklaro_shot_$stamp.png"
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name)
            put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(android.provider.MediaStore.Images.Media.RELATIVE_PATH,
                "Pictures/ScreenRecorder")
            put(android.provider.MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(
            android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Could not create image in Pictures/ScreenRecorder")
        try {
            contentResolver.openOutputStream(uri)?.use { out ->
                if (!bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)) {
                    throw IllegalStateException("PNG encode failed")
                }
            } ?: throw IllegalStateException("Could not open image output")
            val done = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Images.Media.IS_PENDING, 0)
            }
            contentResolver.update(uri, done, null, null)
        } catch (t: Throwable) {
            try { contentResolver.delete(uri, null, null) } catch (_: Throwable) {}
            throw t
        }
        return name
    }

    /** V4: start live captions (mic paths only); failure never blocks recording. */
    private fun startCaptionsIfEnabled() {
        if (!settings.captionsEnabled) return
        if (settings.audioSource != AudioSource.MICROPHONE &&
            settings.audioSource != AudioSource.BOTH) {
            toast("Captions need microphone audio; recording without captions")
            return
        }
        try {
            if (settings.captionOverlay) {
                captionOverlay = CaptionOverlay(this).also { it.show() }
            }
            val captions = LiveCaptions(
                context = this,
                languageTag = settings.captionLanguage,
                onSegment = { seg ->
                    captionSegments += TranscriptSegment(seg.startMs, seg.endMs, seg.text)
                    captionOverlay?.update(seg.text)
                },
                onPartial = { text -> captionOverlay?.update(text) },
                onStatus = { message ->
                    CrashLog.logMessage("LiveCaptions", message, settingsSummary())
                    when {
                        message == "unavailable" -> toast(
                            "Live captions unavailable on this device; " +
                                "recording continues")
                        message.startsWith("error:") -> toast(
                            "Captions stopped (${message.removePrefix("error:")}); " +
                                "recording continues. Check caption language " +
                                "pack / mic permission.")
                    }
                },
            )
            liveCaptions = captions
            Handler(Looper.getMainLooper()).post {
                try {
                    if (!captions.start { elapsedMs() }) {
                        toast("Live captions unavailable on this device; " +
                            "recording continues")
                    }
                } catch (t: Throwable) {
                    CrashLog.logError("LiveCaptions start", t, settingsSummary())
                }
            }
        } catch (t: Throwable) {
            CrashLog.logError("LiveCaptions setup", t, settingsSummary())
            toast("Captions unavailable; recording continues")
        }
    }

    /** V4: persist transcript + tags/chapters/energy sidecars (best-effort). */
    private fun saveSmartSidecars(
        name: String,
        segments: List<TranscriptSegment>,
        energy: List<EnergySample>,
        durationMs: Long,
    ) {
        if (name.isBlank()) return
        if (segments.isEmpty() && energy.isEmpty()) return
        thread(name = "leklaro-smart-save") {
            try {
                if (segments.isNotEmpty()) {
                    SmartStore.saveTranscript(this, name, segments)
                }
                val chapters = if (settings.smartAnalysis) {
                    ChapterHeuristic.chapters(segments, energy, durationMs)
                } else emptyList()
                SmartStore.saveMeta(
                    this, name,
                    SmartMeta(
                        tags = SmartText.autoTags(segments),
                        chapters = chapters,
                        energy = energy,
                    ),
                )
            } catch (t: Throwable) {
                CrashLog.logError("Smart sidecars save", t, settingsSummary())
            }
        }
    }

    private fun settingsSummary(): String =
        "audio=${settings.audioSource} res=${settings.resolution} fps=${settings.fps} " +
            "quality=${settings.quality} countdown=${settings.countdownSec} " +
            "overlay=${settings.overlayEnabled} bubble=${settings.bubbleMode}/$bubbleState " +
            "scope=${settings.captureScope} " +
            "capturedVisible=$capturedContentVisible " +
            "capturedSize=${lastCapturedWidth}x$lastCapturedHeight"

    private fun fail(message: String, cause: Throwable? = null) {
        Log.e(TAG, message, cause)
        CrashLog.logError("RecorderService.fail", cause ?: RuntimeException(message), settingsSummary())
        sessionActive = false
        cleanupSession(deleteOutput = true)
        RecorderState.update {
            it.copy(phase = RecorderPhase.ERROR, errorMessage = message, elapsedMs = 0)
        }
        toast(message)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun releaseEncoders() {
        try { frameTee?.stop() } catch (_: Throwable) {}
        frameTee = null
        try { mediaRecorder?.release() } catch (_: Throwable) {}
        mediaRecorder = null
        try { pipeline?.stop() } catch (_: Throwable) {}
        pipeline = null
        try { virtualDisplay?.release() } catch (_: Throwable) {}
        virtualDisplay = null
    }

    private fun cleanupOutputOnly() {
        try { outputFd?.close() } catch (_: Throwable) {}
        outputFd = null
        outputUri?.let { uri ->
            try { contentResolver.delete(uri, null, null) } catch (_: Throwable) {}
        }
        outputUri = null
    }

    /** Release projection/display/overlay/fd; optionally delete partial file. */
    private fun cleanupSession(deleteOutput: Boolean) {
        timerThread?.interrupt()
        timerThread = null
        overlay?.hide()
        overlay = null
        try { drawing?.hide() } catch (_: Throwable) {}
        drawing = null
        try { facecam?.hide() } catch (_: Throwable) {}
        facecam = null
        try { watermark?.hide() } catch (_: Throwable) {}
        watermark = null
        try { shakeWatcher?.stop() } catch (_: Throwable) {}
        shakeWatcher = null
        try { liveCaptions?.stop() } catch (_: Throwable) {}
        liveCaptions = null
        try { captionOverlay?.hide() } catch (_: Throwable) {}
        captionOverlay = null
        try { frameTee?.stop() } catch (_: Throwable) {}
        frameTee = null
        // Encoders may exist if beginEncoding failed part-way (fail() path).
        try { mediaRecorder?.release() } catch (_: Throwable) {}
        mediaRecorder = null
        try { pipeline?.stop() } catch (_: Throwable) {}
        pipeline = null
        try { virtualDisplay?.release() } catch (_: Throwable) {}
        virtualDisplay = null
        projection?.let {
            try { it.unregisterCallback(projectionCallback) } catch (_: Throwable) {}
            try { it.stop() } catch (_: Throwable) {}
        }
        projection = null
        try { outputFd?.close() } catch (_: Throwable) {}
        outputFd = null
        if (deleteOutput) {
            outputUri?.let { uri ->
                try { contentResolver.delete(uri, null, null) } catch (_: Throwable) {}
            }
        }
        outputUri = null
        releaseWakeLock()
    }

    // ---------------- timer / notification / overlay ----------------

    private fun elapsedMs(): Long {
        if (recordingStartedAtMs == 0L) return 0
        val now = SystemClock.elapsedRealtime()
        val pausedNow = if (paused) now - pauseStartedAtMs else 0
        return (now - recordingStartedAtMs - pausedAccumulatedMs - pausedNow)
            .coerceAtLeast(0)
    }

    private fun startTimer() {
        timerThread?.interrupt()
        timerThread = thread(name = "leklaro-timer", isDaemon = true) {
            var lastNotificationSec = -1L
            while (sessionActive && !Thread.currentThread().isInterrupted) {
                val elapsed = elapsedMs()
                RecorderState.update { it.copy(elapsedMs = elapsed) }
                overlay?.update(elapsed, paused)
                if (settings.stopAfterMin > 0 &&
                    elapsed >= settings.stopAfterMin * 60_000L && !paused) {
                    toast("Auto-stop after ${settings.stopAfterMin} min reached")
                    thread(name = "leklaro-auto-stop") { stopRecording() }
                    break
                }
                val sec = elapsed / 1000
                if (sec != lastNotificationSec) {
                    lastNotificationSec = sec
                    updateNotification()
                }
                try {
                    Thread.sleep(250)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun startForegroundWithTypes() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            // Android 14+: claiming the microphone FGS type without the
            // RECORD_AUDIO runtime permission throws SecurityException.
            // Only claim it for mic sources when permission is granted.
            val micGranted = checkSelfPermission(
                android.Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if ((settings.audioSource == AudioSource.MICROPHONE ||
                    settings.audioSource == AudioSource.BOTH) && micGranted) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            if (settings.facecamEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                checkSelfPermission(android.Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            try {
                startForeground(NOTIFICATION_ID, notification, types)
            } catch (t: SecurityException) {
                // Fall back to mediaProjection-only rather than crashing;
                // mic capture may then be restricted by the platform, but
                // the session start itself must not take the app down.
                CrashLog.logError("startForeground(types=$types) fallback", t, settingsSummary())
                startForeground(
                    NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                )
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification() {
        if (!sessionActive) return
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val state = RecorderState.state.value
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        fun actionPending(action: String, requestCode: Int): PendingIntent =
            PendingIntent.getService(
                this, requestCode, actionIntent(this, action),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

        val title = when (state.phase) {
            RecorderPhase.COUNTDOWN -> "Recording starts in ${state.countdownLeftSec}…"
            RecorderPhase.PAUSED -> "⏸ Paused — ${Format.duration(elapsedMs())}"
            else -> "● Recording — ${Format.duration(elapsedMs())}"
        }
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_record)
            .setContentTitle(title)
            .setContentText(
                "Leklaro Recorder • ${settings.audioSource.label}" +
                    if (settings.captureScope == CaptureScope.SINGLE_APP)
                        " • Single app" else "")
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        if (state.phase == RecorderPhase.RECORDING) {
            builder.addAction(0, "Pause", actionPending(ACTION_PAUSE, 1))
        } else if (state.phase == RecorderPhase.PAUSED) {
            builder.addAction(0, "Resume", actionPending(ACTION_RESUME, 2))
        }
        // Android surfaces at most ~3 notification actions, so while the
        // bubble is a dot/hidden "Show controls" takes the Shot/Mark slots
        // (both are one tap away once the bubble is back). During countdown
        // in AUTO_HIDE/HIDDEN it is offered too — the only on-screen way
        // back besides Stop.
        val bubbleAway = overlay != null &&
            bubbleState != BubbleVisibilityState.VISIBLE
        if (bubbleAway && (state.phase == RecorderPhase.COUNTDOWN ||
                state.phase == RecorderPhase.RECORDING ||
                state.phase == RecorderPhase.PAUSED)) {
            builder.addAction(0, "Show controls", actionPending(ACTION_SHOW_CONTROLS, 6))
        } else if (state.phase == RecorderPhase.RECORDING ||
            state.phase == RecorderPhase.PAUSED) {
            builder.addAction(0, "📷 Shot", actionPending(ACTION_SCREENSHOT, 4))
            builder.addAction(0, "🔖 Mark", actionPending(ACTION_BOOKMARK, 5))
        }
        builder.addAction(0, "Stop", actionPending(ACTION_STOP, 3))
        return builder.build()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    // ---------------- helpers ----------------

    private inline fun <reified T : Enum<T>> enumOr(
        key: String, intent: Intent, fallback: T
    ): T = enumValues<T>().firstOrNull { it.name == intent.getStringExtra(key) } ?: fallback

    private fun displayMetrics(): DisplayMetrics {
        val wm = getSystemService(WindowManager::class.java)
        val metrics = DisplayMetrics()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            metrics.widthPixels = bounds.width()
            metrics.heightPixels = bounds.height()
            metrics.densityDpi = resources.displayMetrics.densityDpi
        } else {
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
        }
        if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) {
            val fallback = resources.displayMetrics
            metrics.widthPixels = fallback.widthPixels
            metrics.heightPixels = fallback.heightPixels
            metrics.densityDpi = fallback.densityDpi
        }
        return metrics
    }

    private fun currentOrientationHint(): Int {
        // Service contexts are not always associated with a display;
        // Context.getDisplay() can throw UnsupportedOperationException.
        val rotation = try {
            @Suppress("DEPRECATION")
            (getSystemService(WindowManager::class.java)).defaultDisplay.rotation
        } catch (_: Throwable) {
            android.view.Surface.ROTATION_0
        }
        return when (rotation) {
            android.view.Surface.ROTATION_90 -> 90
            android.view.Surface.ROTATION_180 -> 180
            android.view.Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK, "LeklaroRecorder::recording"
        ).apply {
            setReferenceCounted(false)
            acquire(4 * 60 * 60 * 1000L) // 4h safety cap
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {}
        wakeLock = null
    }

    /** Throttled toast for single-app resize/visibility hints. */
    private fun scopeToast(message: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastScopeToastAtMs < 10_000) return
        lastScopeToastAtMs = now
        toast(message)
    }

    private fun toast(message: String) {
        // Toasts from a service need the main thread.
        android.os.Handler(mainLooper).post {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }
}
