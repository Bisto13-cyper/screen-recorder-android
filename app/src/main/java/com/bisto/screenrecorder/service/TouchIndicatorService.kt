package com.bisto.screenrecorder.service

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.animation.DecelerateInterpolator
import com.bisto.screenrecorder.core.CrashLog
import com.bisto.screenrecorder.core.RecorderPhase
import com.bisto.screenrecorder.core.RecorderState
import com.bisto.screenrecorder.core.RecorderUiState
import com.bisto.screenrecorder.core.TapEvent
import com.bisto.screenrecorder.core.TapEventStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Optional touch indicator: draws a short expanding ring where the user
 * taps, so viewers of a tutorial recording can see the touches. The ring
 * is an ordinary non-touchable overlay window, so MediaProjection burns it
 * into the recording. The same tap also becomes an auto-zoom marker
 * (time + normalized centre, see [TapEventStore]) so the editor can
 * export a copy that zooms into each tap.
 *
 * ## Privacy
 * - **Off by default.** Android accessibility services can only be turned
 *   on by the user, by hand, in system Settings → Accessibility; the app
 *   cannot enable this itself. [openSettings] merely opens that screen.
 * - **Draws indicators only.** The service configuration
 *   (`res/xml/touch_indicator_accessibility.xml`) declares
 *   `canRetrieveWindowContent="true"` — required by Android to populate
 *   `event.source` bounds at all — requests no touch-exploration or
 *   key-event filtering, and subscribes only to click / touch-interaction
 *   events. This code never reads text, content descriptions, view ids or
 *   window content — the only node property it would ever look at is the
 *   on-screen bounds rectangle of the tapped element, used solely to place
 *   the ring, and the node is recycled immediately.
 * - **Recording only.** Events are ignored unless
 *   [RecorderState] is in [RecorderPhase.RECORDING] *and* the in-app
 *   touch-indicator toggle is on for that recording, so enabling the
 *   service does nothing at all outside an active recording. While
 *   recording, each tap's elapsed time and normalized centre are stored
 *   in app-private storage (`filesDir/taps/`) as auto-zoom markers —
 *   nothing else about the tap or the tapped element is kept.
 *
 * ## Honest limits of the coordinates (read before relying on this)
 * Accessibility events do **not** carry raw touch coordinates — there is
 * no MotionEvent here. The best available approximation is the centre of
 * the tapped element's bounds, which is what this service draws at. That
 * means: taps on large elements ring at the element's centre, not the
 * fingertip; taps that hit no clickable element (empty space, many game /
 * canvas / WebView surfaces) produce no usable event; and scrolls/swipes
 * are not shown at all.
 *
 * Privacy tradeoff, disclosed in-app and in the Android service
 * description: `canRetrieveWindowContent="true"` means the service is
 * technically *able* to retrieve window content. This code reads only
 * the bounds rectangle, never text/content, stores only the tap time
 * and normalized centre as auto-zoom markers (app-private, deleted with
 * the app's data), and also requires the in-app touch-indicator toggle
 * for the current recording.
 */
class TouchIndicatorService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null

    // Main-thread-only: ring views currently attached, oldest first.
    private val activeRings = mutableListOf<RingView>()
    private var lastRingCenterX = Int.MIN_VALUE
    private var lastRingCenterY = Int.MIN_VALUE
    private var lastRingAtMs = 0L

    // Auto-zoom tap capture. The state collector runs on the main
    // thread, same as accessibility events, so these fields need no
    // synchronization; TapEventStore has its own lock regardless.
    private var stateScope: CoroutineScope? = null
    private var stateJob: Job? = null
    private var previousPhase: RecorderPhase? = null
    private var collectingTaps = false

    // Elapsed-clock anchor: RecorderState.elapsedMs only updates every
    // ~250 ms (the recorder's timer), so a tap's time is extrapolated
    // from the last emission: anchorElapsedMs + (now - anchorRealtimeMs).
    // elapsedMs is pause-aware, and the anchor is refreshed on resume,
    // so paused time never leaks into tap times.
    private var anchorElapsedMs = 0L
    private var anchorRealtimeMs = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        try {
            windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        } catch (t: Throwable) {
            CrashLog.logError("TouchIndicatorService.onServiceConnected", t)
        }
        try {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            stateScope = scope
            stateJob = scope.launch {
                RecorderState.state.collect { state -> onRecorderState(state) }
            }
        } catch (t: Throwable) {
            // Rings still work without the collector; taps just are not
            // captured for auto-zoom.
            CrashLog.logError("TouchIndicatorService.stateCollector", t)
        }
    }

    /**
     * Drive the tap session from recording phase transitions. The
     * in-progress file name is not exposed by [RecorderState], so taps
     * collect into TapEventStore's pending file and are claimed under
     * the saved name when it appears (see TapEventStore KDoc).
     */
    private fun onRecorderState(state: RecorderUiState) {
        try {
            val previous = previousPhase
            previousPhase = state.phase
            when (state.phase) {
                RecorderPhase.RECORDING -> {
                    if (previous != RecorderPhase.RECORDING &&
                        previous != RecorderPhase.PAUSED
                    ) {
                        // A new recording started (or this service
                        // connected mid-recording: the collector's first
                        // emission replays the current state).
                        collectingTaps = state.touchIndicatorEnabled
                        if (collectingTaps) TapEventStore.beginSession(this)
                    }
                    // Timer tick, resume, or start: refresh the anchor.
                    // On resume elapsedMs is still the frozen pre-pause
                    // value, which is exactly the right base.
                    anchorElapsedMs = state.elapsedMs
                    anchorRealtimeMs = SystemClock.elapsedRealtime()
                }
                RecorderPhase.PAUSED -> {
                    if (previous == RecorderPhase.RECORDING && collectingTaps) {
                        TapEventStore.flush(this)
                    }
                }
                RecorderPhase.STOPPING -> {
                    if (collectingTaps) TapEventStore.flush(this)
                }
                RecorderPhase.IDLE -> {
                    if (collectingTaps) {
                        val name = state.lastSavedName
                        if (!name.isNullOrBlank()) {
                            TapEventStore.finishSession(this, name)
                        } else {
                            // Stopped without a saved name: nothing to
                            // attach the taps to.
                            TapEventStore.discardSession(this)
                        }
                        collectingTaps = false
                    }
                }
                RecorderPhase.ERROR -> {
                    if (collectingTaps) {
                        TapEventStore.discardSession(this)
                        collectingTaps = false
                    }
                }
                RecorderPhase.COUNTDOWN -> Unit // session starts at RECORDING
            }
        } catch (t: Throwable) {
            CrashLog.logError("TouchIndicatorService.onRecorderState", t)
        }
    }

    /** Pause-aware recording elapsed time at this moment, in ms. */
    private fun tapElapsedMs(state: RecorderUiState): Long {
        val estimated = if (anchorRealtimeMs > 0) {
            anchorElapsedMs +
                (SystemClock.elapsedRealtime() - anchorRealtimeMs)
        } else {
            state.elapsedMs
        }
        return estimated.coerceAtLeast(0)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try {
            if (event == null) return
            // Indicators only while actually recording — not countdown,
            // not paused, not idle.
            val state = RecorderState.state.value
            if (state.phase != RecorderPhase.RECORDING) return
            if (!state.touchIndicatorEnabled) return

            when (event.eventType) {
                AccessibilityEvent.TYPE_VIEW_CLICKED,
                AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
                AccessibilityEvent.TYPE_TOUCH_INTERACTION_START -> Unit
                else -> return
            }

            // Only the bounds rectangle is read — never text or any
            // other node content (see class KDoc).
            val source = event.source ?: return
            val bounds = Rect()
            try {
                source.getBoundsInScreen(bounds)
            } finally {
                @Suppress("DEPRECATION")
                try { source.recycle() } catch (_: Throwable) {}
            }
            if (bounds.isEmpty) return

            // A near-fullscreen bounds rect is a window/root node, not the
            // tapped element; ringing its centre would point at the middle
            // of the screen and mislead viewers. Skip it.
            val metrics = resources.displayMetrics
            if (bounds.width() > metrics.widthPixels * 0.85f &&
                bounds.height() > metrics.heightPixels * 0.85f
            ) {
                return
            }

            val centerX = bounds.centerX()
            val centerY = bounds.centerY()

            // TYPE_TOUCH_INTERACTION_START and TYPE_VIEW_CLICKED often fire
            // for the same tap; don't draw the same ring twice.
            val nowMs = System.currentTimeMillis()
            if (centerX == lastRingCenterX && centerY == lastRingCenterY &&
                nowMs - lastRingAtMs < DEDUPE_MS
            ) {
                return
            }
            lastRingCenterX = centerX
            lastRingCenterY = centerY
            lastRingAtMs = nowMs

            // Auto-zoom marker for this tap (after dedupe, so one
            // physical tap is one marker). Normalized by the current
            // display size; the store no-ops when no session is active.
            if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                TapEventStore.recordTap(
                    this,
                    TapEvent(
                        timeMs = tapElapsedMs(state),
                        xNorm = centerX.toFloat() / metrics.widthPixels,
                        yNorm = centerY.toFloat() / metrics.heightPixels,
                    ),
                )
            }

            // Accessibility callbacks normally arrive on the main thread,
            // but post anyway so window mutation is main-thread by rule,
            // matching the other overlays.
            if (Looper.myLooper() == Looper.getMainLooper()) {
                showRing(centerX, centerY)
            } else {
                mainHandler.post { showRing(centerX, centerY) }
            }
        } catch (t: Throwable) {
            // An accessibility service must never crash the host process
            // (which is also the recording process).
            CrashLog.logError("TouchIndicatorService.onAccessibilityEvent", t)
        }
    }

    override fun onInterrupt() {
        // System is interrupting feedback; drop any rings on screen.
        clearRings()
    }

    override fun onDestroy() {
        clearRings()
        // Flush (do not discard) any in-progress tap session: if the
        // recording still saves, the editor can rescue the pending file.
        try {
            if (collectingTaps) TapEventStore.flush(this)
        } catch (_: Throwable) {
        }
        collectingTaps = false
        try {
            stateJob?.cancel()
            stateScope?.cancel()
        } catch (_: Throwable) {
        }
        stateJob = null
        stateScope = null
        windowManager = null
        super.onDestroy()
    }

    // -- Ring overlay --------------------------------------------------------

    private fun showRing(centerX: Int, centerY: Int) {
        try {
            if (!Settings.canDrawOverlays(this)) return
            val wm = windowManager
                ?: (getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                    .also { windowManager = it }

            // Cap concurrent rings so rapid tapping cannot pile up windows.
            while (activeRings.size >= MAX_RINGS) {
                removeRing(activeRings.first())
            }

            val density = resources.displayMetrics.density
            val sizePx = (RING_SIZE_DP * density).toInt()
            val ring = RingView(this)
            val params = WindowManager.LayoutParams(
                sizePx,
                sizePx,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = centerX - sizePx / 2
                y = centerY - sizePx / 2
            }

            activeRings.add(ring)
            try {
                wm.addView(ring, params)
            } catch (t: Throwable) {
                activeRings.remove(ring)
                CrashLog.logError("TouchIndicatorService.addView", t)
                return
            }
            ring.animateRing { removeRing(ring) }
        } catch (t: Throwable) {
            CrashLog.logError("TouchIndicatorService.showRing", t)
        }
    }

    private fun removeRing(ring: RingView) {
        ring.cancelAnimation()
        activeRings.remove(ring)
        try {
            windowManager?.removeView(ring)
        } catch (_: Throwable) {
            // Already detached — nothing to do.
        }
    }

    private fun clearRings() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { clearRings() }
            return
        }
        // Copy: removeRing mutates activeRings.
        activeRings.toList().forEach { removeRing(it) }
    }

    /** Expanding ring + centre dot, fading out over [RING_DURATION_MS]. */
    private class RingView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private var progress = 0f
        private var animator: ValueAnimator? = null

        fun animateRing(onDone: () -> Unit) {
            cancelAnimation()
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = RING_DURATION_MS
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    progress = it.animatedValue as Float
                    invalidate()
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        onDone()
                    }
                })
                start()
            }
        }

        fun cancelAnimation() {
            // Detach listeners first: cancel() fires onAnimationEnd, whose
            // onDone callback calls back into removeRing/cancelAnimation.
            val current = animator
            animator = null
            try {
                current?.removeAllListeners()
                current?.removeAllUpdateListeners()
                current?.cancel()
            } catch (_: Throwable) {}
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val maxRadius = minOf(width, height) / 2f
            val density = resources.displayMetrics.density

            // Ring: grows from a small circle to full size while fading.
            val radius = maxRadius * (0.25f + 0.7f * progress)
            val alpha = ((1f - progress) * 220).toInt().coerceIn(0, 255)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3f * density
            paint.color = Color.argb(alpha, 34, 211, 238) // Leklaro cyan
            canvas.drawCircle(cx, cy, radius, paint)

            // Centre dot marking the (approximate) tap point.
            paint.style = Paint.Style.FILL
            paint.color = Color.argb(alpha, 255, 255, 255)
            canvas.drawCircle(cx, cy, 4f * density, paint)
        }
    }

    companion object {
        private const val RING_SIZE_DP = 96
        private const val RING_DURATION_MS = 400L
        private const val MAX_RINGS = 5
        private const val DEDUPE_MS = 300L

        /**
         * True if the user has enabled this service in system
         * Settings → Accessibility. Reads the secure setting listing
         * enabled accessibility services and looks for our component.
         */
        fun isEnabled(context: Context): Boolean {
            return try {
                val enabled = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                ) ?: return false
                val expected = ComponentName(context, TouchIndicatorService::class.java)
                enabled.split(':').any { entry ->
                    val component = ComponentName.unflattenFromString(entry)
                    component != null &&
                        component.packageName == expected.packageName &&
                        component.className == expected.className
                }
            } catch (t: Throwable) {
                CrashLog.logError("TouchIndicatorService.isEnabled", t)
                false
            }
        }

        /**
         * Open system Settings → Accessibility so the user can enable or
         * disable the service themselves. The app cannot toggle an
         * accessibility service programmatically — by design.
         */
        fun openSettings(context: Context) {
            try {
                val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            } catch (t: Throwable) {
                CrashLog.logError("TouchIndicatorService.openSettings", t)
            }
        }
    }
}
