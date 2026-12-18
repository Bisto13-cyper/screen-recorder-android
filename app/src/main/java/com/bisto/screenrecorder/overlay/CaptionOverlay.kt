package com.bisto.screenrecorder.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import com.bisto.screenrecorder.core.CrashLog

/**
 * Live-caption bar burned into the recording.
 *
 * A non-touchable, bottom-center [TextView] (dark rounded background, white
 * text, max 2 lines) in a [WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY]
 * window, so MediaProjection captures it like any other on-screen content
 * while touches pass straight through to the app underneath — same approach
 * as [WatermarkOverlay]. Requires SYSTEM_ALERT_WINDOW ("display over other
 * apps"); without it [show] returns false and [update] is a no-op, so
 * captioning can continue transcript-only.
 *
 * Typical use: [show] when recording starts, [update] with each partial /
 * finalized caption (blank text clears the bar), [hide] when recording
 * stops. [update] before/without [show] shows the bar implicitly if
 * permission allows, so callers can simply forward caption text.
 *
 * All methods are safe from any thread (view mutation is posted to the main
 * thread) and never throw — failures go to [CrashLog] and the bar simply
 * does not appear.
 */
class CaptionOverlay(context: Context) {

    private val appContext: Context = context.applicationContext
    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val density = appContext.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()

    // Main-thread-only view state.
    private var view: TextView? = null

    @Volatile
    var isShowing: Boolean = false
        private set

    /**
     * Show the (initially empty/invisible) caption bar.
     *
     * @return false when overlay permission is not granted or the window
     * could not be added; true when showing. When called off the main
     * thread the work is posted and true means "permission granted, show
     * queued" — check [isShowing] for the settled state.
     */
    fun show(): Boolean {
        if (!Settings.canDrawOverlays(appContext)) return false
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { show() }
            return true
        }
        if (view != null) {
            isShowing = true
            return true
        }
        return try {
            val label = TextView(appContext).apply {
                gravity = Gravity.CENTER
                isClickable = false
                isFocusable = false
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                // Keep the pill off the screen edges on narrow displays.
                maxWidth = (appContext.resources.displayMetrics.widthPixels * 0.92f).toInt()
                setPadding(dp(16), dp(10), dp(16), dp(10))
                textSize = 18f
                setTextColor(Color.WHITE)
                setShadowLayer(dp(2).toFloat(), 0f, dp(1).toFloat(), Color.argb(160, 0, 0, 0))
                background = GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor(Color.argb(190, 0, 0, 0))
                }
                // Nothing to say yet: keep the window but draw no pill
                // until the first caption arrives via update().
                visibility = View.INVISIBLE
            }
            @Suppress("DEPRECATION")
            val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                WindowManager.LayoutParams.TYPE_PHONE
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                windowType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                // Sit above the navigation bar / recording controls rather
                // than flush with the bottom edge. FLAG_LAYOUT_IN_SCREEN
                // measures y from the very bottom of the display.
                y = dp(96)
            }
            view = label
            windowManager.addView(label, params)
            isShowing = true
            true
        } catch (t: Throwable) {
            CrashLog.logError("CaptionOverlay.show", t)
            view?.let { removeViewQuietly(it) }
            view = null
            isShowing = false
            false
        }
    }

    /**
     * Set the caption text. Blank text clears and hides the pill (the
     * window stays, ready for the next caption). Shows the bar implicitly
     * if it is not up yet and overlay permission is granted; otherwise a
     * no-op. Safe from any thread — posted to the main thread, in order,
     * so rapid partial updates cannot interleave out of sequence.
     */
    fun update(text: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { update(text) }
            return
        }
        try {
            if (view == null && !show()) return
            val label = view ?: return
            if (text.isBlank()) {
                label.text = ""
                label.visibility = View.INVISIBLE
            } else {
                label.text = text
                label.visibility = View.VISIBLE
            }
        } catch (t: Throwable) {
            CrashLog.logError("CaptionOverlay.update", t)
        }
    }

    /** Remove the caption bar. Safe when not showing, and from any thread. */
    fun hide() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { hide() }
            return
        }
        view?.let { removeViewQuietly(it) }
        view = null
        isShowing = false
    }

    private fun removeViewQuietly(v: TextView) {
        try {
            windowManager.removeView(v)
        } catch (_: Throwable) {
            // Already detached (e.g. permission revoked) — nothing to do.
        }
    }
}
