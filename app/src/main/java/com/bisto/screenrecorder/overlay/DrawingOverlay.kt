package com.bisto.screenrecorder.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.bisto.screenrecorder.core.CrashLog
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

// ---------------------------------------------------------------------------
// Pure model (no Android types; unit-tested in DrawingModelTest)
// ---------------------------------------------------------------------------

enum class DrawTool { PEN, ARROW, CIRCLE, ERASER }

/**
 * One annotation. For [DrawTool.PEN] [points] is the full polyline; for
 * [DrawTool.ARROW] and [DrawTool.CIRCLE] it is exactly two points
 * (start, end) — for a circle, the corners of its bounding box.
 * [color] is an ARGB int (same packing as android.graphics.Color).
 */
data class DrawStroke(
    val tool: DrawTool,
    val color: Int,
    val widthPx: Float,
    val points: List<Pair<Float, Float>>,
)

/**
 * Annotation list with undo/redo. History is snapshot-based: every mutation
 * (add, clear, successful erase) pushes the previous stroke list, so undo
 * restores exactly what was there. Annotation counts are small, so copying
 * the list per edit is cheap and much harder to get wrong than inverse ops.
 */
class DrawingModel {
    private val current = mutableListOf<DrawStroke>()
    private val undoStack = mutableListOf<List<DrawStroke>>()
    private val redoStack = mutableListOf<List<DrawStroke>>()

    /** Defensive copy; mutating the returned list does not affect the model. */
    val strokes: List<DrawStroke> get() = current.toList()

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()

    fun add(stroke: DrawStroke) {
        if (stroke.points.isEmpty()) return
        pushUndo()
        current.add(stroke)
    }

    fun undo() {
        if (undoStack.isEmpty()) return
        redoStack.add(current.toList())
        restore(undoStack.removeAt(undoStack.lastIndex))
    }

    fun redo() {
        if (redoStack.isEmpty()) return
        undoStack.add(current.toList())
        restore(redoStack.removeAt(redoStack.lastIndex))
    }

    fun clear() {
        if (current.isEmpty()) return
        pushUndo()
        current.clear()
    }

    /** Drop all strokes and history (new session; undo cannot resurrect). */
    fun reset() {
        current.clear()
        undoStack.clear()
        redoStack.clear()
    }

    /**
     * Remove every stroke whose geometry passes within [radius] of (x, y)
     * (stroke half-width counts, so thick strokes are easier to hit).
     * Returns true if anything was removed; a miss does not touch history.
     */
    fun eraseAt(x: Float, y: Float, radius: Float): Boolean {
        val kept = current.filter { distanceToStroke(it, x, y) > radius + it.widthPx / 2f }
        if (kept.size == current.size) return false
        pushUndo()
        restore(kept)
        return true
    }

    private fun pushUndo() {
        undoStack.add(current.toList())
        redoStack.clear()
    }

    private fun restore(snapshot: List<DrawStroke>) {
        current.clear()
        current.addAll(snapshot)
    }

    private fun distanceToStroke(stroke: DrawStroke, x: Float, y: Float): Float =
        when (stroke.tool) {
            DrawTool.CIRCLE -> distanceToEllipse(stroke.points, x, y)
            // PEN polyline and ARROW shaft are both segment chains. The
            // arrowhead barbs are not hit-tested; the eraser radius used by
            // the UI is generous enough to cover them via the shaft end.
            else -> distanceToPolyline(stroke.points, x, y)
        }

    private fun distanceToPolyline(points: List<Pair<Float, Float>>, x: Float, y: Float): Float {
        if (points.isEmpty()) return Float.MAX_VALUE
        if (points.size == 1) return hypot(x - points[0].first, y - points[0].second)
        var best = Float.MAX_VALUE
        for (i in 0 until points.lastIndex) {
            val d = pointSegmentDistance(x, y, points[i], points[i + 1])
            if (d < best) best = d
        }
        return best
    }

    private fun distanceToEllipse(points: List<Pair<Float, Float>>, x: Float, y: Float): Float {
        if (points.size < 2) return distanceToPolyline(points, x, y)
        val cx = (points[0].first + points[1].first) / 2f
        val cy = (points[0].second + points[1].second) / 2f
        val rx = abs(points[1].first - points[0].first) / 2f
        val ry = abs(points[1].second - points[0].second) / 2f
        if (rx < 1f || ry < 1f) return hypot(x - cx, y - cy)
        // Sample the outline as a polygon and reuse segment distance.
        val segments = 32
        var best = Float.MAX_VALUE
        var prev = (cx + rx) to cy
        for (i in 1..segments) {
            val angle = (2.0 * Math.PI * i / segments)
            val next = (cx + rx * cos(angle).toFloat()) to (cy + ry * sin(angle).toFloat())
            val d = pointSegmentDistance(x, y, prev, next)
            if (d < best) best = d
            prev = next
        }
        return best
    }

    private fun pointSegmentDistance(
        px: Float, py: Float,
        a: Pair<Float, Float>, b: Pair<Float, Float>,
    ): Float {
        val abx = b.first - a.first
        val aby = b.second - a.second
        val lengthSq = abx * abx + aby * aby
        if (lengthSq == 0f) return hypot(px - a.first, py - a.second)
        val t = (((px - a.first) * abx + (py - a.second) * aby) / lengthSq)
            .coerceIn(0f, 1f)
        return hypot(px - (a.first + t * abx), py - (a.second + t * aby))
    }
}

// ---------------------------------------------------------------------------
// Overlay UI
// ---------------------------------------------------------------------------

/**
 * Fullscreen annotation layer burned into the recording.
 *
 * Two overlay windows:
 *  - a fullscreen transparent canvas. When drawing mode is *inactive* it is
 *    FLAG_NOT_TOUCHABLE, so touches pass through to the app underneath while
 *    the annotations stay visible (and are captured by MediaProjection).
 *    When *active* it takes all touches for drawing — the app underneath
 *    cannot be interacted with until the user taps Done.
 *  - a toolbar (top centre), present only while drawing mode is active.
 *
 * [hide] clears all annotations, so each recording starts clean.
 * [onActiveChanged] (optional) fires when drawing mode toggles, including
 * via the toolbar's Done button, so the service can sync its own UI.
 * All public methods are safe to call from any thread.
 */
class DrawingOverlay(
    private val context: Context,
    private val onActiveChanged: ((Boolean) -> Unit)? = null,
) {
    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()

    private val model = DrawingModel()

    @Volatile private var active = false
    val isActive: Boolean get() = active

    @Volatile private var annotationsVisible = true

    // Main-thread-only view state.
    private var canvasView: DrawingCanvasView? = null
    private var canvasParams: WindowManager.LayoutParams? = null
    private var toolbarView: LinearLayout? = null
    private var toolbarAttached = false

    private var tool = DrawTool.PEN
    private var colorIndex = 0
    private var widthIndex = 1 // 4dp of [2, 4, 8, 14]

    private val toolButtons = mutableMapOf<DrawTool, TextView>()
    private val colorButtons = mutableListOf<TextView>()
    private var thicknessButton: TextView? = null
    private var undoButton: TextView? = null
    private var redoButton: TextView? = null
    private var eyeButton: TextView? = null

    fun show() {
        if (!ensureMain { show() }) return
        if (canvasView != null) return
        if (!Settings.canDrawOverlays(context)) {
            toast("Allow “display over other apps” to draw on screen")
            return
        }
        annotationsVisible = true
        val canvas = DrawingCanvasView()
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            canvasFlags(),
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.START }
        canvasView = canvas
        canvasParams = params
        try {
            windowManager.addView(canvas, params)
        } catch (t: Throwable) {
            CrashLog.logError("DrawingOverlay.show", t)
            canvasView = null
            canvasParams = null
            return
        }
        if (active) attachToolbar()
    }

    fun hide() {
        if (!ensureMain { hide() }) return
        detachToolbar()
        canvasView?.let {
            try { windowManager.removeView(it) } catch (_: Throwable) {}
        }
        canvasView = null
        canvasParams = null
        toolbarView = null
        toolButtons.clear()
        colorButtons.clear()
        model.reset()
        if (active) {
            active = false
            onActiveChanged?.invoke(false)
        }
    }

    fun setDrawingActive(value: Boolean) {
        if (!ensureMain { setDrawingActive(value) }) return
        if (active == value) {
            // Still re-apply: cheap, and repairs any drifted window state.
            applyActiveState()
            return
        }
        active = value
        applyActiveState()
        onActiveChanged?.invoke(value)
    }

    /** Show/hide the annotations themselves (eye button does the same). */
    fun toggleAnnotationsVisible() {
        if (!ensureMain { toggleAnnotationsVisible() }) return
        annotationsVisible = !annotationsVisible
        canvasView?.invalidate()
        refreshToolbar()
    }

    private fun applyActiveState() {
        val canvas = canvasView ?: return // flag stored; show() applies it
        canvasParams?.let { params ->
            params.flags = canvasFlags()
            try { windowManager.updateViewLayout(canvas, params) }
            catch (t: Throwable) { CrashLog.logError("DrawingOverlay.flags", t) }
        }
        if (active) attachToolbar() else detachToolbar()
        canvas.cancelPreview()
    }

    private fun canvasFlags(): Int {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (!active) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        return flags
    }

    // -- Toolbar ------------------------------------------------------------

    private fun attachToolbar() {
        if (toolbarAttached) {
            refreshToolbar()
            return
        }
        val toolbar = toolbarView ?: buildToolbar().also { toolbarView = it }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(48) // clear of the status bar (LAYOUT_IN_SCREEN)
        }
        try {
            windowManager.addView(toolbar, params)
            toolbarAttached = true
            refreshToolbar()
        } catch (t: Throwable) {
            CrashLog.logError("DrawingOverlay.toolbar", t)
        }
    }

    private fun detachToolbar() {
        if (!toolbarAttached) return
        toolbarView?.let {
            try { windowManager.removeView(it) } catch (_: Throwable) {}
        }
        toolbarAttached = false
    }

    private fun buildToolbar(): LinearLayout {
        fun button(label: String, widthDp: Int, desc: String, onClick: () -> Unit) =
            TextView(context).apply {
                text = label
                contentDescription = desc
                gravity = Gravity.CENTER
                textSize = 16f
                setTextColor(Color.WHITE)
                isClickable = true
                isFocusable = false
                layoutParams = LinearLayout.LayoutParams(dp(widthDp), dp(40))
                setOnClickListener { onClick() }
            }

        val row1 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tools = listOf(
            DrawTool.PEN to ("✎" to "Pen"),
            DrawTool.ARROW to ("➤" to "Arrow"),
            DrawTool.CIRCLE to ("○" to "Circle"),
            DrawTool.ERASER to ("⌫" to "Eraser"),
        )
        for ((t, labelDesc) in tools) {
            val b = button(labelDesc.first, 38, labelDesc.second) {
                tool = t
                refreshToolbar()
            }
            toolButtons[t] = b
            row1.addView(b)
        }
        for ((index, color) in COLORS.withIndex()) {
            val b = button("●", 30, "Colour ${index + 1}") {
                colorIndex = index
                refreshToolbar()
            }
            b.setTextColor(color)
            b.textSize = 20f
            colorButtons.add(b)
            row1.addView(b)
        }
        thicknessButton = button("", 38, "Line thickness") {
            widthIndex = (widthIndex + 1) % WIDTHS_DP.size
            refreshToolbar()
        }
        row1.addView(thicknessButton)

        val row2 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        undoButton = button("↩", 44, "Undo") {
            model.undo(); canvasView?.invalidate(); refreshToolbar()
        }
        redoButton = button("↪", 44, "Redo") {
            model.redo(); canvasView?.invalidate(); refreshToolbar()
        }
        val clearButton = button("🗑", 44, "Clear all") {
            model.clear(); canvasView?.invalidate(); refreshToolbar()
        }
        eyeButton = button("👁", 44, "Show or hide annotations") {
            toggleAnnotationsVisible()
        }
        val doneButton = button("Done", 64, "Done drawing") {
            setDrawingActive(false)
        }
        doneButton.textSize = 14f
        row2.addView(undoButton)
        row2.addView(redoButton)
        row2.addView(clearButton)
        row2.addView(eyeButton)
        row2.addView(doneButton)

        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(6), dp(4), dp(6), dp(4))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.argb(235, 7, 24, 46)) // Leklaro navy
                setStroke(dp(1), Color.rgb(34, 211, 238))
            }
            addView(row1)
            addView(row2)
        }
    }

    private fun refreshToolbar() {
        for ((t, b) in toolButtons) b.background = selectionBg(t == tool)
        for ((index, b) in colorButtons.withIndex()) {
            b.background = selectionBg(index == colorIndex)
        }
        thicknessButton?.text = "W${WIDTHS_DP[widthIndex]}"
        undoButton?.alpha = if (model.canUndo) 1f else 0.35f
        redoButton?.alpha = if (model.canRedo) 1f else 0.35f
        eyeButton?.text = if (annotationsVisible) "👁" else "🙈"
    }

    private fun selectionBg(selected: Boolean): GradientDrawable? =
        if (!selected) null else GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(Color.argb(90, 34, 211, 238))
            setStroke(dp(1), Color.rgb(34, 211, 238))
        }

    // -- Canvas -------------------------------------------------------------

    private inner class DrawingCanvasView : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()

        // In-progress stroke (preview) state.
        private var previewPoints: MutableList<Pair<Float, Float>>? = null
        private var eraserPos: Pair<Float, Float>? = null

        fun cancelPreview() {
            previewPoints = null
            eraserPos = null
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (!annotationsVisible) return
            for (stroke in model.strokes) drawStroke(canvas, stroke)
            previewPoints?.let { points ->
                if (points.isNotEmpty()) {
                    drawStroke(canvas, DrawStroke(tool, COLORS[colorIndex],
                        WIDTHS_DP[widthIndex] * density, points))
                }
            }
            eraserPos?.let { (x, y) ->
                paint.color = Color.rgb(34, 211, 238)
                paint.strokeWidth = dp(2).toFloat()
                canvas.drawCircle(x, y, ERASER_RADIUS_DP * density, paint)
            }
        }

        private fun drawStroke(canvas: Canvas, stroke: DrawStroke) {
            if (stroke.points.isEmpty()) return
            paint.color = stroke.color
            paint.strokeWidth = stroke.widthPx
            when (stroke.tool) {
                DrawTool.CIRCLE -> {
                    if (stroke.points.size < 2) {
                        drawDot(canvas, stroke)
                    } else {
                        val (a, b) = stroke.points[0] to stroke.points[1]
                        canvas.drawOval(
                            min(a.first, b.first), min(a.second, b.second),
                            max(a.first, b.first), max(a.second, b.second), paint,
                        )
                    }
                }
                DrawTool.ARROW -> {
                    if (stroke.points.size < 2) drawDot(canvas, stroke)
                    else drawArrow(canvas, stroke)
                }
                else -> drawPen(canvas, stroke) // PEN (ERASER is never stored)
            }
        }

        private fun drawDot(canvas: Canvas, stroke: DrawStroke) {
            paint.style = Paint.Style.FILL
            val p = stroke.points[0]
            canvas.drawCircle(p.first, p.second, max(stroke.widthPx / 2f, 1f), paint)
            paint.style = Paint.Style.STROKE
        }

        private fun drawPen(canvas: Canvas, stroke: DrawStroke) {
            val points = stroke.points
            if (points.size == 1) {
                drawDot(canvas, stroke)
                return
            }
            // Quadratic midpoint smoothing: curve through midpoints using the
            // raw points as control points, so fast strokes don't look angular.
            path.reset()
            path.moveTo(points[0].first, points[0].second)
            for (i in 1 until points.lastIndex) {
                val midX = (points[i].first + points[i + 1].first) / 2f
                val midY = (points[i].second + points[i + 1].second) / 2f
                path.quadTo(points[i].first, points[i].second, midX, midY)
            }
            path.lineTo(points.last().first, points.last().second)
            canvas.drawPath(path, paint)
        }

        private fun drawArrow(canvas: Canvas, stroke: DrawStroke) {
            val (a, b) = stroke.points[0] to stroke.points[1]
            canvas.drawLine(a.first, a.second, b.first, b.second, paint)
            val angle = atan2(b.second - a.second, b.first - a.first)
            val headLength = max(stroke.widthPx * 4f, dp(18).toFloat())
            val spread = 0.45f // radians each side of the shaft direction
            for (sign in listOf(1f, -1f)) {
                val headAngle = angle + Math.PI.toFloat() + sign * spread
                canvas.drawLine(
                    b.first, b.second,
                    b.first + headLength * cos(headAngle),
                    b.second + headLength * sin(headAngle),
                    paint,
                )
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!active) return false // window is NOT_TOUCHABLE then anyway
            val x = event.x
            val y = event.y
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (tool == DrawTool.ERASER) {
                        eraserPos = x to y
                        eraseAt(x, y)
                    } else {
                        previewPoints = mutableListOf(x to y)
                    }
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    when (tool) {
                        DrawTool.ERASER -> {
                            eraserPos = x to y
                            eraseAt(x, y)
                        }
                        DrawTool.PEN -> previewPoints?.let { points ->
                            val last = points.last()
                            if (hypot(x - last.first, y - last.second) > dp(2)) {
                                points.add(x to y)
                            }
                        }
                        else -> previewPoints?.let { points ->
                            // Shapes keep exactly (start, current end).
                            if (points.size == 1) points.add(x to y)
                            else points[1] = x to y
                        }
                    }
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    commitPreview(x, y)
                    eraserPos = null
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    cancelPreview()
                    return true
                }
                else -> return false
            }
        }

        private fun eraseAt(x: Float, y: Float) {
            if (model.eraseAt(x, y, ERASER_RADIUS_DP * density)) refreshToolbar()
        }

        private fun commitPreview(x: Float, y: Float) {
            val points = previewPoints ?: return
            previewPoints = null
            when (tool) {
                DrawTool.PEN -> {
                    // A tap is a dot: single-point stroke.
                    model.add(DrawStroke(tool, COLORS[colorIndex],
                        WIDTHS_DP[widthIndex] * density, points.toList()))
                }
                DrawTool.ARROW, DrawTool.CIRCLE -> {
                    val start = points[0]
                    // Discard accidental taps; a shape needs a real drag.
                    if (hypot(x - start.first, y - start.second) > dp(8)) {
                        model.add(DrawStroke(tool, COLORS[colorIndex],
                            WIDTHS_DP[widthIndex] * density,
                            listOf(start, x to y)))
                    }
                }
                DrawTool.ERASER -> Unit // erasing already happened live
            }
            refreshToolbar()
        }
    }

    // -- Helpers ------------------------------------------------------------

    /** True if already on the main thread (caller proceeds). Otherwise
     *  posts [retry] — the caller's own re-invocation — and returns false,
     *  so callers write `if (!ensureMain { show() }) return`. */
    private fun ensureMain(retry: () -> Unit): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return true
        mainHandler.post(retry)
        return false
    }

    private fun toast(message: String) {
        try { Toast.makeText(context, message, Toast.LENGTH_LONG).show() }
        catch (_: Throwable) {}
    }

    companion object {
        private val COLORS = listOf(
            Color.rgb(255, 59, 48),   // red (default)
            Color.rgb(255, 204, 0),   // yellow
            Color.rgb(52, 199, 89),   // green
            Color.rgb(34, 211, 238),  // Leklaro cyan
            Color.WHITE,
        )
        private val WIDTHS_DP = listOf(2, 4, 8, 14)
        private const val ERASER_RADIUS_DP = 24f
    }
}
