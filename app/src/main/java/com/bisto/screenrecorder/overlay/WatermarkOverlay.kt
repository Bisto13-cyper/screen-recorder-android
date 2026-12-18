package com.bisto.screenrecorder.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import com.bisto.screenrecorder.core.CrashLog

/**
 * Small text watermark burned into the recording.
 *
 * A non-touchable [TextView] in a [WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY]
 * window, so MediaProjection captures it like any other on-screen content
 * while touches pass straight through to the app underneath. Requires
 * SYSTEM_ALERT_WINDOW ("display over other apps"); without it [show] is a
 * silent no-op and recording proceeds without a watermark.
 *
 * [show] is idempotent: calling it again while visible updates the text,
 * position, size and opacity in place instead of stacking a second window.
 * [hide] is likewise safe to call when nothing is showing. Both are safe
 * to call from any thread — view mutation is posted to the main thread,
 * matching [OverlayController] / [DrawingOverlay].
 */
class WatermarkOverlay(private val context: Context) {

    enum class Position { TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT }

    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()

    // Main-thread-only view state.
    private var view: TextView? = null
    private var params: WindowManager.LayoutParams? = null

    @Volatile
    var isShowing: Boolean = false
        private set

    /**
     * Show (or update) the watermark.
     *
     * @param text watermark text; blank text hides the watermark instead.
     * @param position screen corner to anchor to.
     * @param textSizeSp text size in sp, clamped to a sane range.
     * @param opacity overall opacity, 0f (invisible) to 1f (solid).
     */
    fun show(
        text: String,
        position: Position = Position.BOTTOM_RIGHT,
        textSizeSp: Float = 14f,
        opacity: Float = 0.85f,
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { show(text, position, textSizeSp, opacity) }
            return
        }
        if (text.isBlank()) {
            hide()
            return
        }
        if (!Settings.canDrawOverlays(context)) return

        try {
            val existing = view
            if (existing != null) {
                applyStyle(existing, text, textSizeSp, opacity)
                params?.let { p ->
                    applyPosition(p, position)
                    try {
                        windowManager.updateViewLayout(existing, p)
                    } catch (t: Throwable) {
                        CrashLog.logError("WatermarkOverlay.update", t)
                        // Window state is broken; drop it so the next
                        // show() starts from a clean slate.
                        removeViewQuietly(existing)
                        view = null
                        params = null
                        isShowing = false
                    }
                }
                return
            }

            val label = TextView(context).apply {
                gravity = Gravity.CENTER
                isClickable = false
                isFocusable = false
                maxLines = 1
                setPadding(dp(10), dp(4), dp(10), dp(4))
            }
            applyStyle(label, text, textSizeSp, opacity)

            val layoutParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            )
            applyPosition(layoutParams, position)

            view = label
            params = layoutParams
            windowManager.addView(label, layoutParams)
            isShowing = true
        } catch (t: Throwable) {
            CrashLog.logError("WatermarkOverlay.show", t)
            view?.let { removeViewQuietly(it) }
            view = null
            params = null
            isShowing = false
        }
    }

    fun hide() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { hide() }
            return
        }
        view?.let { removeViewQuietly(it) }
        view = null
        params = null
        isShowing = false
    }

    private fun applyStyle(label: TextView, text: String, textSizeSp: Float, opacity: Float) {
        label.text = text
        label.textSize = textSizeSp.coerceIn(8f, 72f)
        label.setTextColor(Color.WHITE)
        // Subtle shadow keeps white text readable over bright content even
        // where the pill background is very transparent.
        label.setShadowLayer(dp(2).toFloat(), 0f, dp(1).toFloat(), Color.argb(160, 0, 0, 0))
        label.background = GradientDrawable().apply {
            cornerRadius = dp(999).toFloat() // pill
            setColor(Color.argb(110, 7, 24, 46)) // Leklaro navy, translucent
        }
        // One alpha for text + pill + shadow together.
        label.alpha = opacity.coerceIn(0f, 1f)
    }

    private fun applyPosition(p: WindowManager.LayoutParams, position: Position) {
        val inset = dp(16)
        // FLAG_LAYOUT_IN_SCREEN means y is measured from the very top of the
        // display, under the status bar; give top corners extra clearance so
        // the watermark does not sit on top of the clock / status icons.
        val topInset = dp(40)
        p.gravity = when (position) {
            Position.TOP_LEFT -> Gravity.TOP or Gravity.START
            Position.TOP_RIGHT -> Gravity.TOP or Gravity.END
            Position.BOTTOM_LEFT -> Gravity.BOTTOM or Gravity.START
            Position.BOTTOM_RIGHT -> Gravity.BOTTOM or Gravity.END
        }
        p.x = inset
        p.y = when (position) {
            Position.TOP_LEFT, Position.TOP_RIGHT -> topInset
            Position.BOTTOM_LEFT, Position.BOTTOM_RIGHT -> inset
        }
    }

    private fun removeViewQuietly(v: TextView) {
        try {
            windowManager.removeView(v)
        } catch (_: Throwable) {
            // Already detached (e.g. permission revoked) — nothing to do.
        }
    }
}
