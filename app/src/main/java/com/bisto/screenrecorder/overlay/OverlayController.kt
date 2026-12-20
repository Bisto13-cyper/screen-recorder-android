package com.bisto.screenrecorder.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.bisto.screenrecorder.core.BubbleButton
import com.bisto.screenrecorder.core.BubbleConfig
import com.bisto.screenrecorder.core.BubbleEdge
import com.bisto.screenrecorder.core.BubbleMode
import com.bisto.screenrecorder.core.BubbleSessionPhase
import com.bisto.screenrecorder.core.BubbleVisibilityLogic
import com.bisto.screenrecorder.core.BubbleVisibilityState
import com.bisto.screenrecorder.core.BubbleWakeSource
import com.bisto.screenrecorder.core.Format
import kotlin.math.abs

/**
 * Floating recording controls (draggable bubble) with 1.5.0 visibility modes.
 *
 * Thin view layer over [BubbleVisibilityLogic] (pure, unit-tested):
 *  - ALWAYS: pill on screen all session (previous behaviour).
 *  - AUTO_HIDE (default): pill shrinks to a tiny dot on the configured edge
 *    after the idle timeout; tap the dot / shake (if enabled) / notification
 *    "Show controls" wakes it, expanded, and idle re-hides it. The dot is a
 *    real window and WILL appear in entire-screen recordings — auto-hide is
 *    less visible, not invisible.
 *  - HIDDEN: no bubble window at all while recording (view removed from the
 *    WindowManager), so it cannot appear in the video. Wake temporarily via
 *    notification / QS / shake (if enabled); idle re-hides.
 *
 * Countdown numerals are shown only in ALWAYS mode; in AUTO_HIDE the
 * countdown is just the edge dot, in HIDDEN nothing. Drawing, facecam,
 * watermark and captions are separate overlays and are unaffected.
 *
 * FLAG_SECURE / TYPE_ACCESSIBILITY_OVERLAY capture exclusion was
 * investigated and deliberately not used — see the rationale in
 * core/BubbleVisibility.kt. The persistent notification remains in every
 * mode; recording is never stealth.
 *
 * Requires SYSTEM_ALERT_WINDOW; if the user declines, recording still works
 * with notification controls only (state machine still runs, nothing
 * attaches, and granting the permission mid-session lets the next
 * wake/tick attach).
 *
 * All view mutation happens on the main thread: public methods post there
 * when called from the recorder's timer/countdown threads. [wake]/[onShake]
 * return their result synchronously and so must be called on the main
 * thread (notification actions and ShakeWatcher both are); off-main calls
 * are posted and return false.
 */
class OverlayController(
    private val context: Context,
    private val onPauseResume: () -> Unit,
    private val onStop: () -> Unit,
    private val onDraw: () -> Unit = {},
    private val onScreenshot: () -> Unit = {},
    private val onBookmark: () -> Unit = {},
    private val onFacecam: () -> Unit = {},
    config: BubbleConfig = BubbleConfig(),
    private val onVisibilityChanged: (BubbleVisibilityState) -> Unit = {},
) {
    private var config: BubbleConfig = config
    private val logic = BubbleVisibilityLogic(config.mode, config.safeIdleSeconds)

    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    // Main-thread-only view state.
    private var root: LinearLayout? = null
    private var timerView: TextView? = null
    private var pauseButton: Button? = null
    private var expandedPanel: LinearLayout? = null
    private var toolsPanel: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var bubbleAttached = false
    private var lastBubbleX = Int.MIN_VALUE
    private var lastBubbleY = Int.MIN_VALUE

    private var dotView: View? = null
    private var dotParams: WindowManager.LayoutParams? = null
    private var dotAttached = false
    private var lastDotX = Int.MIN_VALUE
    private var lastDotY = Int.MIN_VALUE
    private var dotY: Int = -1 // px; -1 = derive from bubble position

    private var expanded = false
    private var paused = false
    private var countdownLeftSec = 0
    private var sessionPhase = BubbleSessionPhase.ENDED
    private var sessionActive = false
    private var lastNotifiedState: BubbleVisibilityState? = null

    /**
     * Full pill actually attached to the WindowManager. Based on the
     * real attachment, not the logic state: without the overlay
     * permission the state can be VISIBLE while nothing is on screen,
     * and callers (notification "Show controls") must know that.
     */
    val isShowing: Boolean get() = bubbleAttached && root != null

    /** Any bubble window (pill or edge dot) actually attached. */
    val isAttached: Boolean
        get() = (bubbleAttached && root != null) ||
            (dotAttached && dotView != null)

    val visibilityState: BubbleVisibilityState get() = logic.state

    val mode: BubbleMode get() = logic.mode

    private fun nowMs(): Long = SystemClock.elapsedRealtime()

    private fun onMain(block: () -> Unit): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return false
        mainHandler.post(block)
        return true
    }

    /**
     * Begin a session. [countdown] true when a countdown precedes encoding
     * (AUTO_HIDE starts as the edge dot, HIDDEN as nothing, ALWAYS shows
     * the countdown numerals).
     */
    fun show(countdown: Boolean = false) {
        if (onMain { show(countdown) }) return
        if (sessionActive) {
            render()
            return
        }
        sessionActive = true
        paused = false
        expanded = false
        countdownLeftSec = 0
        sessionPhase =
            if (countdown) BubbleSessionPhase.COUNTDOWN else BubbleSessionPhase.RECORDING
        try {
            buildViews()
        } catch (t: Throwable) {
            // Overlay is optional; never let it kill a recording.
            root = null
            dotView = null
        }
        logic.onSessionStart(nowMs(), sessionPhase)
        render()
    }

    /** Countdown finished / encoding began. Idempotent. */
    fun onRecordingStarted() {
        if (onMain { onRecordingStarted() }) return
        if (!sessionActive) return
        countdownLeftSec = 0
        if (sessionPhase == BubbleSessionPhase.COUNTDOWN) {
            sessionPhase = BubbleSessionPhase.RECORDING
        }
        logic.onRecordingStarted(nowMs())
        render()
    }

    /**
     * Bring a dot/hidden bubble back, expanded. Returns true only when
     * this call woke it. Main thread only for a meaningful result.
     */
    fun wake(source: BubbleWakeSource): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { wake(source) }
            return false
        }
        if (!sessionActive) return false
        val woke = logic.onWake(source, nowMs(), config.shakeWakeEnabled)
        if (woke) {
            expanded = true
            // Wake hugging the configured edge, level with the dot.
            // Measure with the panels shown: the collapsed pill width
            // would leave the expanded controls hanging off-screen.
            val metrics = context.resources.displayMetrics
            val approxWidth = measureExpandedWidth()
                ?: (200 * metrics.density).toInt()
            params?.x = when (config.edge) {
                BubbleEdge.LEFT -> (8 * metrics.density).toInt()
                BubbleEdge.RIGHT ->
                    (metrics.widthPixels - approxWidth - (8 * metrics.density).toInt())
                        .coerceAtLeast(0)
            }
            render()
        }
        return woke
    }

    /**
     * Shake gesture: wakes when shake-to-wake is enabled and the bubble is
     * not visible. Returns true when it woke, so the service can give wake
     * precedence over shake-to-stop.
     */
    fun onShake(): Boolean = wake(BubbleWakeSource.SHAKE)

    /** Live mode switch; appearance settings apply from the next session. */
    fun setMode(newMode: BubbleMode) {
        if (onMain { setMode(newMode) }) return
        config = config.copy(mode = newMode)
        logic.onModeChange(newMode, nowMs(), sessionPhase)
        if (logic.state != BubbleVisibilityState.VISIBLE) expanded = false
        render()
    }

    fun update(elapsedMs: Long, isPaused: Boolean, countdownLeftSec: Int = 0) {
        if (onMain { update(elapsedMs, isPaused, countdownLeftSec) }) return
        if (!sessionActive) return
        val wasCountdown = this.countdownLeftSec > 0
        this.countdownLeftSec = countdownLeftSec
        when {
            countdownLeftSec > 0 -> sessionPhase = BubbleSessionPhase.COUNTDOWN
            wasCountdown -> {
                // Countdown just ended (service may also call
                // onRecordingStarted explicitly; both are idempotent).
                sessionPhase = BubbleSessionPhase.RECORDING
                logic.onRecordingStarted(nowMs())
            }
            isPaused -> sessionPhase = BubbleSessionPhase.PAUSED
            else -> sessionPhase = BubbleSessionPhase.RECORDING
        }
        if (isPaused != paused) {
            paused = isPaused
            if (isPaused) logic.onPause(nowMs()) else logic.onResume(nowMs())
        }
        timerView?.text = when {
            countdownLeftSec > 0 && logic.showsCountdownText ->
                "Starting in $countdownLeftSec…"
            countdownLeftSec > 0 -> "Ready…" // numerals hidden in AUTO/HIDDEN
            isPaused -> "⏸ ${Format.duration(elapsedMs)}"
            else -> Format.duration(elapsedMs)
        }
        pauseButton?.text = if (isPaused) "Resume" else "Pause"
        // Timer updates double as the idle check (handler is the primary).
        logic.onTick(nowMs(), sessionPhase)
        render()
    }

    /** End the session: remove every bubble window. */
    fun hide() {
        if (onMain { hide() }) return
        sessionActive = false
        sessionPhase = BubbleSessionPhase.ENDED
        mainHandler.removeCallbacks(idleRunnable)
        logic.onSessionEnd()
        detachBubble()
        detachDot()
        root = null
        timerView = null
        pauseButton = null
        expandedPanel = null
        toolsPanel = null
        params = null
        dotView = null
        dotParams = null
        dotY = -1
        expanded = false
        notifyVisibilityChanged()
    }

    // ---------------- view construction ----------------

    // Gravity.LEFT is deliberate (physical x maths, must not mirror
    // in RTL) — see the params below.
    @SuppressLint("RtlHardcoded")
    private fun buildViews() {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val sizeDp = config.safeSizeDp
        val bgColor = BubbleConfig.applyOpacity(config.colorArgb, config.safeOpacity)
        val textColor =
            if (BubbleConfig.isLightColor(config.colorArgb)) Color.rgb(7, 24, 46)
            else Color.WHITE
        val timerTextSp = (sizeDp * 0.27f).coerceIn(12f, 20f)

        val bubble = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(sizeDp)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(sizeDp / 2).toFloat()
                setColor(bgColor)
                setStroke(dp(1), Color.rgb(34, 211, 238))
            }
        }
        val dot = TextView(context).apply {
            text = "●"
            setTextColor(Color.rgb(251, 113, 133))
            textSize = timerTextSp + 1f
        }
        timerView = TextView(context).apply {
            text = "00:00"
            setTextColor(textColor)
            textSize = timerTextSp
            setPadding(dp(6), 0, 0, 0)
        }
        bubble.addView(dot)
        bubble.addView(timerView)

        fun controlButton(label: String, action: () -> Unit) = Button(context).apply {
            text = label
            setOnClickListener {
                logic.onUserInteraction(nowMs())
                try { action() } catch (_: Throwable) {}
                scheduleIdleCheck()
            }
        }

        expandedPanel = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        if (BubbleButton.PAUSE in config.safeButtons) {
            pauseButton = controlButton("Pause") { onPauseResume() }
            expandedPanel?.addView(pauseButton)
        }
        if (BubbleButton.STOP in config.safeButtons) {
            expandedPanel?.addView(controlButton("■ Stop") { onStop() })
        }
        // Minimise always present: collapses in ALWAYS, goes to the dot in
        // AUTO_HIDE, fully hides in HIDDEN — the way back is wake sources.
        expandedPanel?.addView(Button(context).apply {
            text = "—"
            contentDescription = when (config.mode) {
                BubbleMode.ALWAYS -> "Collapse controls"
                BubbleMode.AUTO_HIDE -> "Shrink controls to edge dot"
                BubbleMode.HIDDEN -> "Hide controls"
            }
            setOnClickListener {
                logic.onMinimise(nowMs())
                expanded = false
                render()
            }
        })

        // Creator tools, filtered to the user's chosen buttons and
        // wrapped two per row so the expanded bubble can never grow
        // wider than the screen (a single row of four tool buttons
        // pushed Stop off the right edge on narrow displays).
        fun toolButton(label: String, action: () -> Unit) = Button(context).apply {
            text = label
            textSize = 12f
            setOnClickListener {
                logic.onUserInteraction(nowMs())
                try { action() } catch (_: Throwable) {}
                scheduleIdleCheck()
            }
        }
        val tools = mutableListOf<Pair<String, () -> Unit>>()
        if (BubbleButton.DRAW in config.safeButtons) {
            tools += "✏ Draw" to { onDraw() }
        }
        if (BubbleButton.SCREENSHOT in config.safeButtons) {
            tools += "📷 Shot" to { onScreenshot() }
        }
        if (BubbleButton.BOOKMARK in config.safeButtons) {
            tools += "🔖 Mark" to { onBookmark() }
        }
        if (BubbleButton.FACECAM in config.safeButtons) {
            tools += "🎥 Face" to { onFacecam() }
        }
        toolsPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(4), 0, 0)
            for (rowTools in tools.chunked(2)) {
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    for ((label, action) in rowTools) {
                        addView(toolButton(label, action))
                    }
                })
            }
        }

        root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(bubble)
            addView(expandedPanel)
            addView(toolsPanel)
        }

        val metrics = context.resources.displayMetrics
        params = overlayParams().apply {
            // Physical LEFT, not START: x maths below is in physical pixels
            // and must not mirror in RTL locales.
            gravity = Gravity.TOP or Gravity.LEFT
            x = when (config.edge) {
                BubbleEdge.LEFT -> dp(16)
                BubbleEdge.RIGHT -> (metrics.widthPixels - dp(200)).coerceAtLeast(0)
            }
            y = dp(120)
        }
        attachDrag(bubble)

        // Tiny edge dot for AUTO_HIDE: solid disc in the bubble colour with
        // a red centre, so it still reads as "recording" at a glance.
        val dotSizePx = dp(config.edgeDotDp)
        dotView = View(context).apply {
            contentDescription = "Show recording controls"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(bgColor)
                setStroke(dp(2), Color.rgb(251, 113, 133))
            }
            layoutParams = LinearLayout.LayoutParams(dotSizePx, dotSizePx)
        }
        dotParams = overlayParams().apply {
            width = dotSizePx
            height = dotSizePx
            gravity = Gravity.TOP or Gravity.LEFT // physical, see bubble params
        }
        attachDotTouch(dotView!!)
    }

    private fun overlayParams() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    )

    // ---------------- render / attach-detach ----------------

    private val idleRunnable = Runnable {
        if (!sessionActive) return@Runnable
        logic.onTick(nowMs(), sessionPhase)
        render()
    }

    private fun scheduleIdleCheck() {
        mainHandler.removeCallbacks(idleRunnable)
        if (!sessionActive) return
        val remaining = logic.idleRemainingMs(nowMs(), sessionPhase) ?: return
        // +50 ms so the tick lands just past the deadline, not before it.
        mainHandler.postDelayed(idleRunnable, remaining + 50L)
    }

    /** Make the attached windows match [logic.state]. Main thread only. */
    private fun render() {
        if (!sessionActive) return
        when (logic.state) {
            BubbleVisibilityState.VISIBLE -> {
                detachDot()
                attachBubble()
            }
            BubbleVisibilityState.EDGE_DOT -> {
                expanded = false
                detachBubble()
                attachDot()
            }
            BubbleVisibilityState.HIDDEN -> {
                expanded = false
                detachBubble()
                detachDot()
            }
        }
        applyExpanded()
        notifyVisibilityChanged()
        scheduleIdleCheck()
    }

    private fun attachBubble() {
        val view = root ?: return
        val p = params ?: return
        if (!Settings.canDrawOverlays(context)) return
        val metrics = context.resources.displayMetrics
        // Wake near the dot the user tapped / the configured edge.
        if (dotY >= 0) p.y = dotY
        // view.width/height are stale (or 0) before layout and after an
        // expand/collapse, so clamp against a fresh measure.
        val (w, h) = measureRoot()
        p.x = p.x.coerceIn(0, (metrics.widthPixels - w).coerceAtLeast(0))
        p.y = BubbleConfig.clampY(p.y, metrics.heightPixels, h)
        try {
            if (bubbleAttached) {
                // render() runs on every timer update; only relayout when
                // the position actually changed (never fight a drag).
                if (p.x != lastBubbleX || p.y != lastBubbleY) {
                    windowManager.updateViewLayout(view, p)
                }
            } else {
                windowManager.addView(view, p)
                bubbleAttached = true
            }
            lastBubbleX = p.x
            lastBubbleY = p.y
        } catch (_: Throwable) {
            bubbleAttached = false
        }
    }

    private fun detachBubble() {
        val view = root
        if (view == null) {
            bubbleAttached = false
            return
        }
        if (!bubbleAttached) return
        // Remember where the pill was so the dot/wake stay in place.
        params?.let { dotY = it.y }
        try { windowManager.removeView(view) } catch (_: Throwable) {}
        bubbleAttached = false
    }

    private fun attachDot() {
        val view = dotView ?: return
        val p = dotParams ?: return
        if (!Settings.canDrawOverlays(context)) return
        val metrics = context.resources.displayMetrics
        if (dotY < 0) dotY = params?.y ?: (120 * metrics.density).toInt()
        p.x = BubbleConfig.edgeDotX(config.edge, metrics.widthPixels, p.width)
        p.y = BubbleConfig.clampY(dotY, metrics.heightPixels, p.height)
        dotY = p.y
        try {
            if (dotAttached) {
                if (p.x != lastDotX || p.y != lastDotY) {
                    windowManager.updateViewLayout(view, p)
                }
            } else {
                windowManager.addView(view, p)
                dotAttached = true
            }
            lastDotX = p.x
            lastDotY = p.y
        } catch (_: Throwable) {
            dotAttached = false
        }
    }

    private fun detachDot() {
        val view = dotView
        if (view == null) {
            dotAttached = false
            return
        }
        if (!dotAttached) return
        dotParams?.let { dotY = it.y }
        try { windowManager.removeView(view) } catch (_: Throwable) {}
        dotAttached = false
    }

    private fun applyExpanded() {
        val showPanels = expanded && logic.state == BubbleVisibilityState.VISIBLE
        expandedPanel?.visibility = if (showPanels) View.VISIBLE else View.GONE
        val hasTools = (toolsPanel?.childCount ?: 0) > 0
        toolsPanel?.visibility =
            if (showPanels && hasTools) View.VISIBLE else View.GONE
        // Expanding grows the window; pull it back on screen (tap-expand
        // and wake both land here) so Pause/Stop are never off-edge.
        clampBubbleToScreen()
    }

    /** Fresh measured size of the bubble root, capped at the display. */
    private fun measureRoot(): Pair<Int, Int> {
        val view = root ?: return 0 to 0
        val metrics = context.resources.displayMetrics
        view.measure(
            View.MeasureSpec.makeMeasureSpec(
                metrics.widthPixels, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(
                metrics.heightPixels, View.MeasureSpec.AT_MOST),
        )
        return view.measuredWidth to view.measuredHeight
    }

    /**
     * Width the bubble will have once expanded, measured with the
     * panels temporarily shown (the bubble is detached while waking,
     * so nothing flickers). Null when there is no root view.
     */
    private fun measureExpandedWidth(): Int? {
        if (root == null) return null
        expandedPanel?.visibility = View.VISIBLE
        if ((toolsPanel?.childCount ?: 0) > 0) {
            toolsPanel?.visibility = View.VISIBLE
        }
        val width = measureRoot().first
        // Restore panel visibility for the pre-wake state; render()
        // right after this applies the real expanded state.
        expandedPanel?.visibility = View.GONE
        toolsPanel?.visibility = View.GONE
        return width.takeIf { it > 0 }
    }

    /** Re-clamp an attached bubble after it changed size. */
    private fun clampBubbleToScreen() {
        val view = root ?: return
        val p = params ?: return
        if (!bubbleAttached) return
        val metrics = context.resources.displayMetrics
        val (w, h) = measureRoot()
        p.x = p.x.coerceIn(0, (metrics.widthPixels - w).coerceAtLeast(0))
        p.y = BubbleConfig.clampY(p.y, metrics.heightPixels, h)
        if (p.x != lastBubbleX || p.y != lastBubbleY) {
            try {
                windowManager.updateViewLayout(view, p)
                lastBubbleX = p.x
                lastBubbleY = p.y
            } catch (_: Throwable) {
                bubbleAttached = false
            }
        }
    }

    private fun notifyVisibilityChanged() {
        val state = logic.state
        if (state == lastNotifiedState) return
        lastNotifiedState = state
        try { onVisibilityChanged(state) } catch (_: Throwable) {}
    }

    // ---------------- touch ----------------

    private fun attachDrag(handle: View) {
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false
        handle.setOnTouchListener { _, event ->
            val p = params ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = p.x; startY = p.y
                    touchX = event.rawX; touchY = event.rawY
                    moved = false
                    logic.onUserInteraction(nowMs())
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 12 || abs(dy) > 12) moved = true
                    if (moved) {
                        val metrics = context.resources.displayMetrics
                        // measured* covers the just-expanded size
                        // before the next layout pass lands.
                        val rootW = maxOf(root?.width ?: 0,
                            root?.measuredWidth ?: 0)
                        val rootH = maxOf(root?.height ?: 0,
                            root?.measuredHeight ?: 0)
                        p.x = (startX + dx).coerceIn(
                            0, (metrics.widthPixels - rootW)
                                .coerceAtLeast(0))
                        p.y = BubbleConfig.clampY(
                            startY + dy, metrics.heightPixels, rootH)
                        dotY = p.y
                        root?.let {
                            if (bubbleAttached) {
                                try { windowManager.updateViewLayout(it, p) }
                                catch (_: Throwable) {}
                            }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    logic.onUserInteraction(nowMs())
                    if (!moved) {
                        expanded = !expanded // tap toggles controls
                        applyExpanded()
                    }
                    scheduleIdleCheck()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    scheduleIdleCheck()
                    true
                }
                else -> false
            }
        }
    }

    /** Dot: tap wakes expanded; vertical drag repositions along the edge. */
    private fun attachDotTouch(dot: View) {
        var startY = 0
        var touchY = 0f
        var moved = false
        dot.setOnTouchListener { _, event ->
            val p = dotParams ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startY = p.y
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dy) > 12) moved = true
                    if (moved) {
                        val metrics = context.resources.displayMetrics
                        p.y = BubbleConfig.clampY(startY + dy, metrics.heightPixels, p.height)
                        dotY = p.y
                        if (dotAttached) {
                            try { windowManager.updateViewLayout(dot, p) }
                            catch (_: Throwable) {}
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) wake(BubbleWakeSource.TAP_DOT)
                    true
                }
                else -> false
            }
        }
    }

    companion object {
        fun canDraw(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
                Settings.canDrawOverlays(context)
    }
}
