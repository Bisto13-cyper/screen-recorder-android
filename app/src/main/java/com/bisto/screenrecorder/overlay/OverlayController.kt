package com.bisto.screenrecorder.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.bisto.screenrecorder.core.Format
import kotlin.math.abs

/**
 * Floating recording controls (draggable bubble).
 *
 * This is a *visible* indicator as much as a control: while recording, the
 * bubble with its red dot + timer stays on screen so recording is never
 * hidden. It can be minimised to the dot, but the persistent notification
 * remains regardless. Requires SYSTEM_ALERT_WINDOW; if the user declines,
 * recording still works with notification controls only.
 */
class OverlayController(
    private val context: Context,
    private val onPauseResume: () -> Unit,
    private val onStop: () -> Unit,
    private val onDraw: () -> Unit = {},
    private val onScreenshot: () -> Unit = {},
    private val onBookmark: () -> Unit = {},
    private val onFacecam: () -> Unit = {},
) {
    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    // All view mutation must happen on the main thread: the recorder's
    // timer/countdown threads call update() and would otherwise throw
    // CalledFromWrongThreadException and kill the app mid-recording.
    private val mainHandler = Handler(Looper.getMainLooper())
    private var root: LinearLayout? = null
    private var timerView: TextView? = null
    private var pauseButton: Button? = null
    private var expandedPanel: LinearLayout? = null
    private var toolsPanel: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var expanded = false
    private var paused = false

    val isShowing: Boolean get() = root != null

    fun show() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { show() }
            return
        }
        if (root != null) return
        if (!Settings.canDrawOverlays(context)) return

        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val bubble = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(28).toFloat()
                setColor(Color.argb(235, 7, 24, 46)) // Leklaro navy
                setStroke(dp(1), Color.rgb(34, 211, 238))
            }
        }
        val dot = TextView(context).apply {
            text = "●"
            setTextColor(Color.rgb(251, 113, 133))
            textSize = 16f
        }
        timerView = TextView(context).apply {
            text = "00:00"
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(dp(6), 0, 0, 0)
        }
        bubble.addView(dot)
        bubble.addView(timerView)

        expandedPanel = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        pauseButton = Button(context).apply {
            text = "Pause"
            setOnClickListener { onPauseResume() }
        }
        val stopButton = Button(context).apply {
            text = "■ Stop"
            setOnClickListener { onStop() }
        }
        val minimiseButton = Button(context).apply {
            text = "—"
            setOnClickListener { setExpanded(false) }
        }
        expandedPanel?.addView(pauseButton)
        expandedPanel?.addView(stopButton)
        expandedPanel?.addView(minimiseButton)

        // V2 creator tools row: drawing, screenshot, bookmark, facecam.
        toolsPanel = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            setPadding(0, dp(4), 0, 0)
        }
        fun toolButton(label: String, action: () -> Unit) = Button(context).apply {
            text = label
            textSize = 12f
            setOnClickListener {
                try { action() } catch (_: Throwable) {}
            }
        }
        toolsPanel?.addView(toolButton("✏ Draw") { onDraw() })
        toolsPanel?.addView(toolButton("📷 Shot") { onScreenshot() })
        toolsPanel?.addView(toolButton("🔖 Mark") { onBookmark() })
        toolsPanel?.addView(toolButton("🎥 Face") { onFacecam() })

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(bubble)
            addView(expandedPanel)
            addView(toolsPanel)
        }
        root = container

        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(120)
        }

        attachDrag(bubble)
        try {
            windowManager.addView(container, params)
        } catch (t: Throwable) {
            root = null
        }
    }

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
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 12 || abs(dy) > 12) moved = true
                    if (moved) {
                        p.x = startX + dx
                        p.y = startY + dy
                        root?.let {
                            try { windowManager.updateViewLayout(it, p) }
                            catch (_: Throwable) {}
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) setExpanded(!expanded) // tap toggles controls
                    true
                }
                else -> false
            }
        }
    }

    private fun setExpanded(value: Boolean) {
        expanded = value
        expandedPanel?.visibility = if (value) View.VISIBLE else View.GONE
        toolsPanel?.visibility = if (value) View.VISIBLE else View.GONE
    }

    fun update(elapsedMs: Long, isPaused: Boolean, countdownLeftSec: Int = 0) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { update(elapsedMs, isPaused, countdownLeftSec) }
            return
        }
        paused = isPaused
        timerView?.text = when {
            countdownLeftSec > 0 -> "Starting in $countdownLeftSec…"
            isPaused -> "⏸ ${Format.duration(elapsedMs)}"
            else -> Format.duration(elapsedMs)
        }
        pauseButton?.text = if (isPaused) "Resume" else "Pause"
    }

    fun hide() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { hide() }
            return
        }
        root?.let {
            try { windowManager.removeView(it) } catch (_: Throwable) {}
        }
        root = null
        timerView = null
        pauseButton = null
        expandedPanel = null
        toolsPanel = null
        params = null
        expanded = false
    }

    companion object {
        fun canDraw(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
                Settings.canDrawOverlays(context)
    }
}
