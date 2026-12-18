package com.bisto.screenrecorder.speech

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.bisto.screenrecorder.core.CrashLog

/**
 * One finalized caption utterance, timed against the recording clock.
 *
 * [startMs] / [endMs] are milliseconds on whatever clock the caller's
 * `elapsedProvider` reports (expected: pause-aware recording elapsed time),
 * so a segment can be dropped straight into a transcript / subtitle track
 * for the finished recording.
 */
data class CaptionSegment(
    val startMs: Long,
    val endMs: Long,
    val text: String,
)

/**
 * Continuous live captions via the platform [SpeechRecognizer].
 *
 * The recognizer is a one-shot API (one utterance per `startListening`), so
 * this class re-arms it after every result / recoverable error to fake a
 * continuous stream for the length of a recording. Partial hypotheses are
 * forwarded to [onPartial] for an on-screen caption bar; finalized
 * utterances are timed, collected in [segments], and forwarded to
 * [onSegment].
 *
 * ## Privacy / network
 * On Android 12+ (API 31) the **on-device** recognizer
 * ([SpeechRecognizer.createOnDeviceSpeechRecognizer]) is strongly preferred
 * when [SpeechRecognizer.isOnDeviceRecognitionAvailable] reports one: audio
 * is processed locally and never leaves the device. Only when no on-device
 * recognizer exists does this fall back to the default system recognizer
 * ([SpeechRecognizer.createSpeechRecognizer]). That fallback is typically
 * provided by another app (often Google's) and **may stream microphone audio
 * to that provider's servers** — [RecognizerIntent.EXTRA_PREFER_OFFLINE] is
 * set, but it is only a hint the provider may ignore. This app itself still
 * has no INTERNET permission; the recognizer service does any networking
 * under its own identity. [usingOnDeviceRecognition] tells the caller which
 * path was taken so the UI can disclose it. If the on-device recognizer
 * exists but has no model for the requested language it errors
 * (ERROR_LANGUAGE_UNAVAILABLE) and captions stop — this class deliberately
 * does **not** silently downgrade to the network recognizer.
 *
 * ## Microphone contention (known limit)
 * [SpeechRecognizer] opens its own microphone capture; it cannot be fed the
 * recording pipeline's PCM. While recording with mic audio, two captures run
 * concurrently. Android 10+ shares the mic between apps, but depending on
 * the device / provider one capture may be silenced, ducked, or fail with
 * ERROR_AUDIO / ERROR_CLIENT. Expect captions to be most reliable when the
 * recording itself is silent or internal-audio-only, and treat mic+caption
 * combinations as best-effort. Internal (playback) audio is never captioned
 * — the recognizer only hears the microphone.
 *
 * ## Threading / lifecycle
 * [start] should be called on the main thread ([SpeechRecognizer] requires
 * it); calls from other threads are posted to the main thread. All callbacks
 * ([onSegment], [onPartial], [onStatus]) fire on the main thread. Nothing in
 * this class throws: every recognizer interaction is guarded and failures go
 * to [CrashLog] plus an [onStatus] update. RECORD_AUDIO must already be
 * granted by the caller. Create one instance per recording — [segments]
 * accumulates for the life of the instance (see [clearSegments]).
 *
 * Status strings passed to [onStatus]: `"listening"`, `"paused"`,
 * `"stopped"`, `"unavailable"`, `"error:<SpeechRecognizer error code>"`.
 */
class LiveCaptions(
    context: Context,
    private val languageTag: String,
    private val onSegment: (CaptionSegment) -> Unit,
    private val onPartial: (String) -> Unit,
    private val onStatus: (String) -> Unit,
) {
    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var isRunning: Boolean = false
        private set

    /** True once started via the on-device recognizer (audio stays local). */
    @Volatile
    var usingOnDeviceRecognition: Boolean = false
        private set

    private val collected = mutableListOf<CaptionSegment>()

    /** Snapshot of finalized segments so far, in order. Safe from any thread. */
    val segments: List<CaptionSegment>
        get() = synchronized(collected) { collected.toList() }

    // ---- Main-thread-only state below. ----
    private var recognizer: SpeechRecognizer? = null
    private var elapsedProvider: (() -> Long)? = null
    private var paused = false
    private var listening = false
    private var consecutiveErrors = 0
    private var utteranceStartMs: Long? = null
    private var lastPartial: String = ""
    private var pendingRestart: Runnable? = null

    /**
     * Start captioning. [elapsedProvider] supplies pause-aware recording
     * elapsed time in ms and is sampled at utterance start/end, so segment
     * timing automatically excludes paused stretches if the provider does.
     *
     * @return false (with `onStatus("unavailable")`) when the device has no
     * usable recognizer at all; true when listening has begun (or was
     * already running). When called off the main thread the work is posted
     * and true is returned optimistically — watch [onStatus] for the result.
     */
    fun start(elapsedProvider: () -> Long): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { start(elapsedProvider) }
            return true
        }
        if (isRunning) return true
        return try {
            val created = createRecognizer() ?: run {
                notifyStatus("unavailable")
                return false
            }
            recognizer = created
            this.elapsedProvider = elapsedProvider
            consecutiveErrors = 0
            paused = false
            isRunning = true
            beginListening()
            true
        } catch (t: Throwable) {
            CrashLog.logError("LiveCaptions.start", t)
            teardownRecognizer()
            isRunning = false
            notifyStatus("unavailable")
            false
        }
    }

    /**
     * Stop captioning and destroy the recognizer. Any pending partial
     * hypothesis is flushed as a final segment first, so the last spoken
     * words are not lost. [segments] remains readable afterwards.
     * Safe to call when not running, and from any thread.
     */
    fun stop() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { stop() }
            return
        }
        if (!isRunning && recognizer == null) return
        try {
            flushPartialAsSegment()
        } catch (t: Throwable) {
            CrashLog.logError("LiveCaptions.stop.flush", t)
        }
        isRunning = false
        paused = false
        cancelPendingRestart()
        teardownRecognizer()
        utteranceStartMs = null
        lastPartial = ""
        notifyStatus("stopped")
    }

    /**
     * Pause listening without destroying the recognizer (recording paused).
     * A pending partial is flushed as a segment ending at the pause point.
     * Segment timing stays correct as long as the elapsed provider supplied
     * to [start] is itself pause-aware.
     */
    fun pause() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { pause() }
            return
        }
        if (!isRunning || paused) return
        paused = true
        cancelPendingRestart()
        try {
            flushPartialAsSegment()
        } catch (t: Throwable) {
            CrashLog.logError("LiveCaptions.pause.flush", t)
        }
        utteranceStartMs = null
        lastPartial = ""
        try {
            recognizer?.cancel()
        } catch (t: Throwable) {
            CrashLog.logError("LiveCaptions.pause", t)
        }
        listening = false
        notifyStatus("paused")
    }

    /** Resume after [pause]. No-op when not running or not paused. */
    fun resume() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { resume() }
            return
        }
        if (!isRunning || !paused) return
        paused = false
        consecutiveErrors = 0
        beginListening()
    }

    /** Drop collected segments (e.g. reusing one instance for a new take). */
    fun clearSegments() {
        synchronized(collected) { collected.clear() }
    }

    // ------------------------------------------------------------------
    // Recognizer setup
    // ------------------------------------------------------------------

    private fun createRecognizer(): SpeechRecognizer? {
        // Prefer fully on-device recognition (API 31+): no audio leaves the
        // device. Fall back to the default system recognizer only when no
        // on-device one is available — see the class KDoc on privacy.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val onDevice = try {
                SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)
            } catch (t: Throwable) {
                CrashLog.logError("LiveCaptions.isOnDeviceRecognitionAvailable", t)
                false
            }
            if (onDevice) {
                usingOnDeviceRecognition = true
                return SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext)
            }
        }
        val available = try {
            SpeechRecognizer.isRecognitionAvailable(appContext)
        } catch (t: Throwable) {
            CrashLog.logError("LiveCaptions.isRecognitionAvailable", t)
            false
        }
        if (!available) return null
        usingOnDeviceRecognition = false
        return SpeechRecognizer.createSpeechRecognizer(appContext)
    }

    private fun buildIntent(): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
            )
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // Hint only: ask the provider to stay offline where it can.
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
            val tag = languageTag.trim()
            if (tag.isNotEmpty() && !tag.equals("default", ignoreCase = true)) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
            }
        }

    private fun beginListening() {
        if (!isRunning || paused) return
        val rec = recognizer ?: return
        try {
            rec.setRecognitionListener(listener)
            utteranceStartMs = null
            lastPartial = ""
            rec.startListening(buildIntent())
            listening = true
            notifyStatus("listening")
        } catch (t: Throwable) {
            // startListening itself blew up (provider died, mic busy…).
            // Route through the same backoff path as a listener error.
            CrashLog.logError("LiveCaptions.beginListening", t)
            listening = false
            handleError(SpeechRecognizer.ERROR_CLIENT)
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        if (!isRunning || paused) return
        cancelPendingRestart()
        val runnable = Runnable {
            pendingRestart = null
            beginListening()
        }
        pendingRestart = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun cancelPendingRestart() {
        pendingRestart?.let { mainHandler.removeCallbacks(it) }
        pendingRestart = null
    }

    private fun teardownRecognizer() {
        val rec = recognizer ?: return
        recognizer = null
        listening = false
        try {
            rec.cancel()
        } catch (t: Throwable) {
            CrashLog.logError("LiveCaptions.cancel", t)
        }
        try {
            rec.destroy()
        } catch (t: Throwable) {
            CrashLog.logError("LiveCaptions.destroy", t)
        }
    }

    // ------------------------------------------------------------------
    // Segment bookkeeping
    // ------------------------------------------------------------------

    private fun nowMs(): Long = try {
        (elapsedProvider?.invoke() ?: 0L).coerceAtLeast(0L)
    } catch (t: Throwable) {
        CrashLog.logError("LiveCaptions.elapsedProvider", t)
        0L
    }

    private fun emitSegment(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val end = nowMs()
        val start = (utteranceStartMs ?: end).coerceIn(0L, end)
        val segment = CaptionSegment(startMs = start, endMs = end, text = clean)
        synchronized(collected) { collected.add(segment) }
        try {
            onSegment(segment)
        } catch (t: Throwable) {
            CrashLog.logError("LiveCaptions.onSegment", t)
        }
    }

    /** Emit the latest partial hypothesis as a segment, if there is one. */
    private fun flushPartialAsSegment() {
        if (lastPartial.isNotBlank()) emitSegment(lastPartial)
        lastPartial = ""
    }

    private fun notifyPartial(text: String) {
        try {
            onPartial(text)
        } catch (t: Throwable) {
            CrashLog.logError("LiveCaptions.onPartial", t)
        }
    }

    private fun notifyStatus(status: String) {
        try {
            onStatus(status)
        } catch (t: Throwable) {
            CrashLog.logError("LiveCaptions.onStatus", t)
        }
    }

    private fun bestText(results: Bundle?): String {
        val list = try {
            results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
        } catch (t: Throwable) {
            CrashLog.logError("LiveCaptions.results", t)
            null
        }
        return list?.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    }

    // ------------------------------------------------------------------
    // Error handling / restart policy
    // ------------------------------------------------------------------

    private fun handleError(error: Int) {
        listening = false
        if (!isRunning || paused) return

        // Silence is the normal state of a screen recording, not a failure:
        // NO_MATCH / SPEECH_TIMEOUT just mean nobody spoke during that
        // window. Re-arm quickly and don't count them toward the error cap,
        // or captions would die after a quiet stretch.
        if (error == SpeechRecognizer.ERROR_NO_MATCH ||
            error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
        ) {
            utteranceStartMs = null
            lastPartial = ""
            scheduleRestart(SILENCE_RESTART_DELAY_MS)
            return
        }

        // Errors retrying cannot fix: missing RECORD_AUDIO, or (numeric
        // codes from newer APIs) language not supported / model not
        // downloaded. Stop rather than spin; the caller can surface it.
        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ||
            error == ERROR_LANGUAGE_NOT_SUPPORTED ||
            error == ERROR_LANGUAGE_UNAVAILABLE
        ) {
            CrashLog.logMessage("LiveCaptions", "fatal recognizer error $error, stopping")
            stop()
            // After stop() so "error:…" is the final status, not "stopped".
            notifyStatus("error:$error")
            return
        }

        consecutiveErrors++
        notifyStatus("error:$error")
        if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
            CrashLog.logMessage(
                "LiveCaptions",
                "giving up after $consecutiveErrors consecutive errors (last: $error)",
            )
            stop()
            notifyStatus("error:$error")
            return
        }

        if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
            // A previous session is still winding down; cancel hard and
            // give it longer before re-arming.
            try {
                recognizer?.cancel()
            } catch (t: Throwable) {
                CrashLog.logError("LiveCaptions.busyCancel", t)
            }
        }
        // Exponential backoff: 500ms, 1s, 2s, 4s, then capped at 5s.
        val shift = (consecutiveErrors - 1).coerceIn(0, 4)
        val delay = (BASE_BACKOFF_MS shl shift).coerceAtMost(MAX_BACKOFF_MS)
        utteranceStartMs = null
        lastPartial = ""
        scheduleRestart(delay)
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            // Provisional utterance start; onBeginningOfSpeech refines it.
            if (utteranceStartMs == null) utteranceStartMs = nowMs()
        }

        override fun onBeginningOfSpeech() {
            utteranceStartMs = nowMs()
        }

        override fun onRmsChanged(rmsdB: Float) = Unit

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() = Unit

        override fun onError(error: Int) {
            try {
                handleError(error)
            } catch (t: Throwable) {
                CrashLog.logError("LiveCaptions.onError", t)
            }
        }

        override fun onResults(results: Bundle?) {
            try {
                listening = false
                val text = bestText(results)
                if (text.isNotEmpty()) {
                    consecutiveErrors = 0
                    emitSegment(text)
                }
                utteranceStartMs = null
                lastPartial = ""
                // Continuous captions: immediately listen for the next
                // utterance (small delay — some providers reject an
                // instant re-arm with ERROR_RECOGNIZER_BUSY).
                if (isRunning && !paused) {
                    scheduleRestart(
                        if (text.isEmpty()) SILENCE_RESTART_DELAY_MS
                        else RESULT_RESTART_DELAY_MS,
                    )
                }
            } catch (t: Throwable) {
                CrashLog.logError("LiveCaptions.onResults", t)
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            try {
                val text = bestText(partialResults)
                if (text.isNotEmpty()) {
                    if (utteranceStartMs == null) utteranceStartMs = nowMs()
                    lastPartial = text
                    consecutiveErrors = 0
                    notifyPartial(text)
                }
            } catch (t: Throwable) {
                CrashLog.logError("LiveCaptions.onPartialResults", t)
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private companion object {
        const val MAX_CONSECUTIVE_ERRORS = 8
        const val BASE_BACKOFF_MS = 500L
        const val MAX_BACKOFF_MS = 5_000L
        const val SILENCE_RESTART_DELAY_MS = 300L
        const val RESULT_RESTART_DELAY_MS = 150L

        // SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED (API 33) and
        // ERROR_LANGUAGE_UNAVAILABLE (API 31), as literals so referencing
        // them needs no API-level guard on older devices.
        const val ERROR_LANGUAGE_NOT_SUPPORTED = 12
        const val ERROR_LANGUAGE_UNAVAILABLE = 13
    }
}
