package com.bisto.screenrecorder.editor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import com.bisto.screenrecorder.core.TranscriptSegment

/**
 * Renders burned-in captions + text overlays into a transparent bitmap
 * the size of the export frame; the transcode GL pipeline draws it as a
 * second alpha-blended quad over the (filtered) video frame. Rendering a
 * fresh bitmap only happens when the visible overlay state changes
 * (see [cacheKey]) — most frames reuse the uploaded texture.
 *
 * Text is drawn with Canvas/Paint (bold sans, word-wrapped, optional
 * rounded backdrop) rather than a GL text atlas: captions change at most
 * a few times per second, so bitmap cost is negligible next to decode.
 */
object OverlayRenderer {

    /** Caption text visible at [sourceMs], or null between segments. */
    fun activeCaption(
        segments: List<TranscriptSegment>,
        sourceMs: Long,
    ): String? = segments.firstOrNull {
        sourceMs >= it.startMs && sourceMs < it.endMs &&
            it.text.isNotBlank()
    }?.text?.trim()

    /** Text overlays visible at [sourceMs]. */
    fun activeTexts(texts: List<TextOverlay>, sourceMs: Long): List<TextOverlay> =
        texts.filter { it.isActiveAt(sourceMs) && it.text.isNotBlank() }

    /**
     * Identity of one overlay frame: equal keys render identically, so
     * the GL texture only re-uploads when this changes.
     */
    fun cacheKey(
        outW: Int,
        outH: Int,
        captionText: String?,
        captionStyle: CaptionStyle,
        activeTexts: List<TextOverlay>,
    ): String = buildString {
        append(outW).append('x').append(outH)
        append("|cap:").append(captionText ?: "")
        if (captionText != null) {
            append(':').append(captionStyle.size.name)
            append(':').append(captionStyle.textColorArgb)
            append(':').append(captionStyle.backgroundArgb)
            append(':').append(captionStyle.atBottom)
        }
        for (text in activeTexts) {
            append("|t:").append(text.id).append(':').append(text.text)
            append(':').append(text.xNorm).append(':').append(text.yNorm)
            append(':').append(text.sizeFraction)
            append(':').append(text.colorArgb)
            append(':').append(text.backgroundArgb)
        }
    }

    /**
     * Render one overlay frame, or null when nothing is visible (the GL
     * pass is then skipped entirely). Caller owns/recycles the bitmap.
     */
    fun render(
        outW: Int,
        outH: Int,
        captionText: String?,
        captionStyle: CaptionStyle,
        activeTexts: List<TextOverlay>,
    ): Bitmap? {
        if (outW <= 0 || outH <= 0) return null
        if (captionText.isNullOrBlank() && activeTexts.isEmpty()) return null
        val bitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        if (!captionText.isNullOrBlank()) {
            drawCaption(canvas, outW, outH, captionText, captionStyle)
        }
        for (text in activeTexts) {
            drawTextOverlay(canvas, outW, outH, text)
        }
        return bitmap
    }

    private fun drawCaption(
        canvas: Canvas,
        outW: Int,
        outH: Int,
        text: String,
        style: CaptionStyle,
    ) {
        val paint = textPaint(
            sizePx = style.size.heightFraction * outH,
            colorArgb = style.textColorArgb,
        )
        val maxWidth = outW * 0.92f
        val lines = wrap(text, paint, maxWidth).take(3)
        if (lines.isEmpty()) return
        val lineHeight = paint.fontSpacing
        val blockHeight = lineHeight * lines.size
        val margin = outH * 0.045f
        val blockTop = if (style.atBottom) {
            outH - margin - blockHeight
        } else {
            margin
        }
        drawBackdrop(
            canvas, lines, paint, centreX = outW / 2f,
            blockTop = blockTop, lineHeight = lineHeight,
            backgroundArgb = style.backgroundArgb,
        )
        lines.forEachIndexed { index, line ->
            val baseline = blockTop + lineHeight * (index + 1) -
                paint.fontMetrics.descent
            canvas.drawText(line, outW / 2f, baseline, paint)
        }
    }

    private fun drawTextOverlay(
        canvas: Canvas,
        outW: Int,
        outH: Int,
        overlay: TextOverlay,
    ) {
        val clean = overlay.sanitized()
        val paint = textPaint(
            sizePx = clean.sizeFraction * outH,
            colorArgb = clean.colorArgb,
        )
        val maxWidth = outW * 0.92f
        val lines = clean.text.split('\n')
            .flatMap { wrap(it, paint, maxWidth) }
            .take(4)
        if (lines.isEmpty()) return
        val lineHeight = paint.fontSpacing
        val blockHeight = lineHeight * lines.size
        val centreX = clean.xNorm * outW
        val blockTop = (clean.yNorm * outH - blockHeight / 2f)
            .coerceIn(0f, (outH - blockHeight).coerceAtLeast(0f))
        drawBackdrop(
            canvas, lines, paint, centreX = centreX,
            blockTop = blockTop, lineHeight = lineHeight,
            backgroundArgb = clean.backgroundArgb,
        )
        lines.forEachIndexed { index, line ->
            val baseline = blockTop + lineHeight * (index + 1) -
                paint.fontMetrics.descent
            canvas.drawText(line, centreX, baseline, paint)
        }
    }

    private fun textPaint(sizePx: Float, colorArgb: Int): Paint = Paint(
        Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sizePx.coerceAtLeast(8f)
        color = colorArgb
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    /** Rounded backdrop behind a centred text block (skipped if alpha 0). */
    private fun drawBackdrop(
        canvas: Canvas,
        lines: List<String>,
        paint: Paint,
        centreX: Float,
        blockTop: Float,
        lineHeight: Float,
        backgroundArgb: Int,
    ) {
        if ((backgroundArgb ushr 24) == 0) {
            // No backdrop: a soft shadow keeps text readable instead.
            paint.setShadowLayer(paint.textSize * 0.08f, 0f,
                paint.textSize * 0.04f, 0xCC000000.toInt())
            return
        }
        val widest = lines.maxOf { paint.measureText(it) }
        val padX = paint.textSize * 0.45f
        val padY = paint.textSize * 0.22f
        val rect = RectF(
            centreX - widest / 2f - padX,
            blockTop - padY,
            centreX + widest / 2f + padX,
            blockTop + lineHeight * lines.size + padY,
        )
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = backgroundArgb
            style = Paint.Style.FILL
        }
        val radius = paint.textSize * 0.28f
        canvas.drawRoundRect(rect, radius, radius, bgPaint)
    }

    /** Greedy word wrap to [maxWidth] px; long words are hard-broken. */
    private fun wrap(text: String, paint: Paint, maxWidth: Float): List<String> {
        val words = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        val lines = mutableListOf<String>()
        var current = StringBuilder()
        fun flush() {
            if (current.isNotEmpty()) {
                lines += current.toString()
                current = StringBuilder()
            }
        }
        for (word in words) {
            val candidate = if (current.isEmpty()) word
                else "$current $word"
            if (paint.measureText(candidate) <= maxWidth) {
                current = StringBuilder(candidate)
            } else {
                flush()
                if (paint.measureText(word) <= maxWidth) {
                    current = StringBuilder(word)
                } else {
                    // Single word wider than the frame: break by chars.
                    var rest = word
                    while (rest.isNotEmpty()) {
                        val count = paint.breakText(rest, true, maxWidth, null)
                            .coerceAtLeast(1)
                        lines += rest.substring(0, count)
                        rest = rest.substring(count)
                    }
                }
            }
        }
        flush()
        return lines
    }
}
