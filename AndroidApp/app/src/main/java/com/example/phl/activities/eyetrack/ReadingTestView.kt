package com.example.phl.activities.eyetrack

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.text.TextPaint
import android.util.AttributeSet
import android.view.View

/**
 * Draws the reading test page: all of [lines] at once, on one page.
 *
 * The text is scaled *up* until the widest line spans the view (or the whole
 * block fills its height, whichever runs out first). Lines are never
 * stretched or justified — justification leaves ugly rivers of space and
 * stretching distorts the letters, and neither tells the clinician anything
 * useful — so what fills the width is the type size, and shorter lines simply
 * end earlier. Line [lines] keep their own indentation and the block as a
 * whole is centred, both vertically and horizontally.
 *
 * This is a pure drawing view with no animation: the owning activity keeps
 * the clock and toggles the page, so there is nothing to pause or resume
 * here.
 */
class ReadingTestView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var lines: List<String> = emptyList()
        set(value) {
            field = value
            refit()
            invalidate()
        }

    /** Text colour; defaults to near-black, for a white page. */
    var textColor: Int = DEFAULT_TEXT_COLOR
        set(value) {
            field = value
            textPaint.color = value
            invalidate()
        }

    // Blank space kept at the edges, as a fraction of the view's size. Small:
    // the point of this test is that the text is big.
    private val marginFraction = 0.03f

    // Multiple of the font's natural line height. The poem needs a little air
    // between lines so that indentation and line ends are easy to follow.
    private val lineSpacing = 1.18f

    // Metrics of the last fitting pass; the paint holds the same size they
    // were computed with.
    private var textSizePx = 0f
    private var blockWidth = 0f
    private var lineHeight = 0f

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = textColor
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        refit()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (lines.isEmpty() || textSizePx <= 0f) return

        val metrics = textPaint.fontMetrics
        val left = paddingLeft + (contentWidth() - blockWidth) / 2f
        val top = paddingTop + (contentHeight() - lineHeight * lines.size) / 2f
        for ((i, line) in lines.withIndex()) {
            // The baseline sits one ascent below the top of the line's box.
            canvas.drawText(line, left, top + i * lineHeight - metrics.ascent, textPaint)
        }
    }

    /**
     * Picks the largest text size at which the widest line fits the width and
     * the whole block fits the height. Both grow with the size, so "fits" is
     * monotonic in it and a binary search lands on the boundary.
     */
    private fun refit() {
        val availableWidth = contentWidth() - 2f * width * marginFraction
        val availableHeight = contentHeight() - 2f * height * marginFraction
        if (lines.isEmpty() || availableWidth <= 0f || availableHeight <= 0f) {
            textSizePx = 0f
            return
        }

        var fits = MIN_TEXT_SIZE
        var tooBig = MAX_TEXT_SIZE
        repeat(FIT_ITERATIONS) {
            val candidate = (fits + tooBig) / 2f
            if (measureFits(candidate, availableWidth, availableHeight)) {
                fits = candidate
            } else {
                tooBig = candidate
            }
        }

        // measureFits leaves the paint on the candidate it last tried, so
        // re-apply the winner to draw with.
        measureFits(fits, availableWidth, availableHeight)
        textSizePx = fits
    }

    /** Space left after padding; the activity pads the top and bottom for
     * its timer and "Done reading" button. */
    private fun contentWidth(): Float = (width - paddingLeft - paddingRight).toFloat()

    private fun contentHeight(): Float = (height - paddingTop - paddingBottom).toFloat()

    private fun measureFits(size: Float, availableWidth: Float, availableHeight: Float): Boolean {
        applyMetrics(size)
        return blockWidth <= availableWidth && lineHeight * lines.size <= availableHeight
    }

    private fun applyMetrics(size: Float) {
        textPaint.textSize = size
        var widest = 0f
        for (line in lines) {
            val w = textPaint.measureText(line)
            if (w > widest) widest = w
        }
        blockWidth = widest
        lineHeight = textPaint.fontSpacing * lineSpacing
    }

    companion object {
        private const val DEFAULT_TEXT_COLOR = 0xFF101820.toInt()
        // Far past anything a screen can show: the search only needs a bound.
        private const val MIN_TEXT_SIZE = 8f
        private const val MAX_TEXT_SIZE = 400f
        private const val FIT_ITERATIONS = 24
    }
}
