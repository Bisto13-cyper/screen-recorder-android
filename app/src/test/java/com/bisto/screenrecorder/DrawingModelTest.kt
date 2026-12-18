package com.bisto.screenrecorder

import com.bisto.screenrecorder.overlay.DrawStroke
import com.bisto.screenrecorder.overlay.DrawTool
import com.bisto.screenrecorder.overlay.DrawingModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DrawingModelTest {

    private val red = 0xFFFF0000.toInt()

    private fun pen(vararg points: Pair<Float, Float>, widthPx: Float = 4f) =
        DrawStroke(DrawTool.PEN, red, widthPx, points.toList())

    @Test
    fun addUndoRedo() {
        val model = DrawingModel()
        assertFalse(model.canUndo)
        assertFalse(model.canRedo)

        model.add(pen(0f to 0f, 10f to 10f))
        model.add(pen(20f to 20f, 30f to 30f))
        assertEquals(2, model.strokes.size)
        assertTrue(model.canUndo)

        model.undo()
        assertEquals(1, model.strokes.size)
        assertTrue(model.canRedo)

        model.redo()
        assertEquals(2, model.strokes.size)
        assertFalse(model.canRedo)

        model.undo()
        model.undo()
        assertTrue(model.strokes.isEmpty())
        assertFalse(model.canUndo)
        // Undo/redo past the ends are no-ops, not crashes.
        model.undo()
        assertTrue(model.strokes.isEmpty())
    }

    @Test
    fun newStrokeClearsRedoStack() {
        val model = DrawingModel()
        model.add(pen(0f to 0f, 1f to 1f))
        model.undo()
        assertTrue(model.canRedo)
        model.add(pen(5f to 5f, 6f to 6f))
        assertFalse(model.canRedo)
        model.redo() // must not resurrect the undone stroke
        assertEquals(1, model.strokes.size)
        assertEquals(5f to 5f, model.strokes[0].points[0])
    }

    @Test
    fun emptyStrokeIsIgnored() {
        val model = DrawingModel()
        model.add(DrawStroke(DrawTool.PEN, red, 4f, emptyList()))
        assertTrue(model.strokes.isEmpty())
        assertFalse(model.canUndo)
    }

    @Test
    fun clearIsUndoableAndNoOpWhenEmpty() {
        val model = DrawingModel()
        model.clear()
        assertFalse(model.canUndo)

        model.add(pen(0f to 0f, 1f to 1f))
        model.add(pen(2f to 2f, 3f to 3f))
        model.clear()
        assertTrue(model.strokes.isEmpty())

        model.undo()
        assertEquals(2, model.strokes.size)
        model.redo()
        assertTrue(model.strokes.isEmpty())
    }

    @Test
    fun eraseHitsSegmentMiddleNotJustPoints() {
        val model = DrawingModel()
        // Long horizontal stroke; erase near its middle, far from both points.
        model.add(pen(0f to 100f, 200f to 100f))
        assertTrue(model.eraseAt(100f, 105f, radius = 10f))
        assertTrue(model.strokes.isEmpty())

        // And undo brings it back.
        model.undo()
        assertEquals(1, model.strokes.size)
    }

    @Test
    fun eraseMissReturnsFalseAndLeavesHistoryAlone() {
        val model = DrawingModel()
        model.add(pen(0f to 0f, 10f to 0f))
        assertFalse(model.eraseAt(500f, 500f, radius = 10f))
        assertEquals(1, model.strokes.size)
        // Only the add is on the undo stack: one undo empties the model.
        model.undo()
        assertTrue(model.strokes.isEmpty())
        assertFalse(model.canUndo)
    }

    @Test
    fun eraseOnlyRemovesStrokesWithinRadius() {
        val model = DrawingModel()
        model.add(pen(0f to 0f, 100f to 0f))
        model.add(pen(0f to 200f, 100f to 200f))
        assertTrue(model.eraseAt(50f, 0f, radius = 20f))
        assertEquals(1, model.strokes.size)
        assertEquals(200f, model.strokes[0].points[0].second)
    }

    @Test
    fun eraseAccountsForStrokeWidth() {
        val model = DrawingModel()
        // 40px-wide stroke: a point 25px from the centreline is on the ink,
        // so a small eraser radius still hits via the half-width allowance.
        model.add(pen(0f to 0f, 100f to 0f, widthPx = 40f))
        assertTrue(model.eraseAt(50f, 25f, radius = 10f))
        assertTrue(model.strokes.isEmpty())
    }

    @Test
    fun eraseCircleOutlineButNotCentre() {
        val model = DrawingModel()
        // Bounding box (0,0)-(200,100): centre (100,50), radii (100,50).
        model.add(DrawStroke(DrawTool.CIRCLE, red, 4f,
            listOf(0f to 0f, 200f to 100f)))
        // Centre of the ellipse is not ink: small eraser there misses.
        assertFalse(model.eraseAt(100f, 50f, radius = 5f))
        assertEquals(1, model.strokes.size)
        // Rightmost point of the outline is ink.
        assertTrue(model.eraseAt(200f, 50f, radius = 5f))
        assertTrue(model.strokes.isEmpty())
    }

    @Test
    fun eraseArrowShaft() {
        val model = DrawingModel()
        model.add(DrawStroke(DrawTool.ARROW, red, 4f,
            listOf(0f to 0f, 100f to 100f)))
        assertTrue(model.eraseAt(50f, 52f, radius = 5f))
        assertTrue(model.strokes.isEmpty())
    }

    @Test
    fun eraseSinglePointDot() {
        val model = DrawingModel()
        model.add(pen(50f to 50f))
        assertFalse(model.eraseAt(90f, 50f, radius = 10f))
        assertTrue(model.eraseAt(55f, 50f, radius = 10f))
        assertTrue(model.strokes.isEmpty())
    }

    @Test
    fun resetDropsStrokesAndHistory() {
        val model = DrawingModel()
        model.add(pen(0f to 0f, 1f to 1f))
        model.reset()
        assertTrue(model.strokes.isEmpty())
        assertFalse(model.canUndo)
        assertFalse(model.canRedo)
        model.undo() // cannot resurrect the previous session
        assertTrue(model.strokes.isEmpty())
    }

    @Test
    fun strokesListIsACopy() {
        val model = DrawingModel()
        model.add(pen(0f to 0f, 1f to 1f))
        // The exposed list is a defensive copy (unmodifiable): mutating
        // it must not affect the model, whether it throws or not.
        try {
            @Suppress("UNCHECKED_CAST")
            (model.strokes as MutableList<DrawStroke>).clear()
        } catch (_: UnsupportedOperationException) {
            // unmodifiable copy — also fine
        }
        assertEquals(1, model.strokes.size)
    }
}
