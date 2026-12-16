package com.example.phl.activities.rhythm

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max

/**
 * Results graph for Finger Tapping Rhythm.
 *
 * Two charts sharing one time axis (the 30 s run):
 *
 *  1. **Measured gap** — the thumb-to-fingertip distance the camera saw, in
 *     hand-span units, with the closed / open thresholds and the dead band
 *     drawn in. This is the "how far did they actually open and close" trace.
 *  2. **Cue vs hand** — the square wave the game asked for, the state the
 *     hand tracker saw, and a bar per prompt spanning its centreline-to-grace
 *     window coloured by whether it was answered in time.
 *
 * Faint block bands and labels mark the four finger blocks, so both charts
 * line up with index → middle → ring → pinky.
 */
class RhythmResultsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var session: RhythmSession? = null

    private val density = resources.displayMetrics.density

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(dp(9f), dp(7f)), 0f)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 255, 255, 255)
        textSize = dp(11f)
    }
    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(90, 255, 255, 255)
    }

    private val border = RectF()
    private val clip = RectF()
    private val path = Path()

    /** Replaces the data shown and redraws. */
    fun setSession(session: RhythmSession) {
        this.session = session
        invalidate()
    }

    private fun dp(v: Float): Float = v * density

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val s = session ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f || s.total == 0) return

        val padLeft = dp(56f)
        val padRight = dp(16f)
        val padTop = dp(26f)
        val padBottom = dp(26f)
        val chartLeft = padLeft
        val chartRight = w - padRight
        val chartWidth = max(1f, chartRight - chartLeft)

        val totalH = max(1f, h - padTop - padBottom)
        val gapLabels = dp(34f)
        val chartStack = max(1f, totalH - gapLabels)
        val topH = chartStack * 0.62f
        val stateH = chartStack * 0.38f
        val topBottom = padTop + topH
        val stateTop = topBottom + gapLabels
        val stateBottom = stateTop + stateH

        val duration = s.durationMs.coerceAtLeast(1L)
        fun xFor(tMs: Long): Float = chartLeft + chartWidth * (tMs.toFloat() / duration)

        val yMax = niceCeil(max((s.maxDistanceNorm ?: RhythmTuning.OPEN_ABOVE) * 1.1f, 1.0f))
        fun yForDist(d: Float): Float = topBottom - (d / yMax) * topH

        // --- block bands + separators (shared by both charts) --------------
        val bandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        RhythmTuning.FINGERS.forEachIndexed { i, finger ->
            val x0 = chartLeft + chartWidth * i / RhythmTuning.FINGERS.size
            val x1 = chartLeft + chartWidth * (i + 1) / RhythmTuning.FINGERS.size
            bandPaint.color = RhythmPalette.fingerColor(finger)
            bandPaint.alpha = 26
            canvas.drawRect(x0, padTop, x1, stateBottom, bandPaint)
        }
        strokePaint.color = Color.argb(70, 255, 255, 255)
        strokePaint.strokeWidth = dp(1.5f)
        for (i in 1 until RhythmTuning.FINGERS.size) {
            val x = chartLeft + chartWidth * i / RhythmTuning.FINGERS.size
            canvas.drawLine(x, padTop, x, stateBottom, strokePaint)
        }

        // --- chart 1: measured thumb–finger gap ---------------------------
        border.set(chartLeft, padTop, chartRight, topBottom)
        axisPaint.strokeWidth = dp(1f)
        canvas.drawRect(border, axisPaint)

        // Dead band (neither clearly closed nor clearly open).
        fillPaint.color = Color.argb(38, 255, 255, 255)
        canvas.drawRect(
            chartLeft,
            yForDist(RhythmTuning.OPEN_ABOVE),
            chartRight,
            yForDist(RhythmTuning.CLOSED_BELOW),
            fillPaint,
        )

        // Y grid + labels.
        var level = 0f
        while (level <= yMax + 0.001f) {
            val y = yForDist(level)
            canvas.drawLine(chartLeft, y, chartRight, y, axisPaint)
            textPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(
                formatLevel(level),
                chartLeft - dp(6f),
                y + dp(4f),
                textPaint,
            )
            level += 0.5f
        }
        textPaint.textAlign = Paint.Align.LEFT
        canvas.drawText("gap (× hand span)", chartLeft, padTop - dp(10f), textPaint)

        // Threshold lines.
        dashPaint.strokeWidth = dp(1.8f)
        dashPaint.color = RhythmPalette.CLOSED_CUE
        canvas.drawLine(
            chartLeft, yForDist(RhythmTuning.CLOSED_BELOW),
            chartRight, yForDist(RhythmTuning.CLOSED_BELOW), dashPaint,
        )
        dashPaint.color = RhythmPalette.OPEN_CUE
        canvas.drawLine(
            chartLeft, yForDist(RhythmTuning.OPEN_ABOVE),
            chartRight, yForDist(RhythmTuning.OPEN_ABOVE), dashPaint,
        )
        textPaint.textAlign = Paint.Align.RIGHT
        textPaint.color = RhythmPalette.CLOSED_CUE
        canvas.drawText(
            "closed", chartRight - dp(4f), yForDist(RhythmTuning.CLOSED_BELOW) - dp(3f), textPaint,
        )
        textPaint.color = RhythmPalette.OPEN_CUE
        canvas.drawText(
            "open", chartRight - dp(4f), yForDist(RhythmTuning.OPEN_ABOVE) - dp(3f), textPaint,
        )
        textPaint.color = Color.argb(200, 255, 255, 255)
        textPaint.textAlign = Paint.Align.LEFT

        // The trace, broken wherever the hand was not tracked.
        strokePaint.strokeWidth = dp(2.4f)
        strokePaint.color = Color.WHITE
        path.reset()
        var prevIdx = -2
        s.samples.forEachIndexed { i, sample ->
            if (!sample.handPresent) {
                prevIdx = -2
                return@forEachIndexed
            }
            val x = xFor(sample.tMs)
            val y = yForDist(sample.distanceNorm)
            if (i == prevIdx + 1) path.lineTo(x, y) else path.moveTo(x, y)
            prevIdx = i
        }
        canvas.save()
        clip.set(chartLeft, padTop - dp(2f), chartRight, topBottom + dp(2f))
        canvas.clipRect(clip)
        canvas.drawPath(path, strokePaint)
        canvas.restore()

        // --- block labels between the charts ------------------------------
        textPaint.textAlign = Paint.Align.CENTER
        RhythmTuning.FINGERS.forEachIndexed { i, finger ->
            val x = chartLeft + chartWidth * (2 * i + 1) / (2 * RhythmTuning.FINGERS.size)
            textPaint.color = RhythmPalette.fingerColor(finger)
            canvas.drawText(finger.shortLabel, x, topBottom + dp(20f), textPaint)
        }

        // --- chart 2: game cue vs hand ------------------------------------
        textPaint.color = Color.argb(200, 255, 255, 255)
        border.set(chartLeft, stateTop, chartRight, stateBottom)
        canvas.drawRect(border, axisPaint)

        val openY = stateTop + dp(6f)
        val closedY = stateBottom - dp(6f)
        fun yForState(state: RequiredState): Float =
            if (state == RequiredState.OPEN) openY else closedY

        // Faint guide lines for the two levels.
        strokePaint.color = Color.argb(60, 255, 255, 255)
        strokePaint.strokeWidth = dp(1f)
        canvas.drawLine(chartLeft, openY, chartRight, openY, strokePaint)
        canvas.drawLine(chartLeft, closedY, chartRight, closedY, strokePaint)

        // What the game asked for: a step wave following the cue sequence.
        strokePaint.strokeWidth = dp(2.6f)
        strokePaint.color = RhythmPalette.OPEN_CUE
        path.reset()
        var first = true
        for ((i, p) in s.prompts.withIndex()) {
            val x0 = xFor(p.spawnMs)
            val x1 = if (i + 1 < s.prompts.size) xFor(s.prompts[i + 1].spawnMs) else chartRight
            val y = yForState(p.required)
            if (first) {
                path.moveTo(x0, y)
                first = false
            } else {
                path.lineTo(x0, y)
            }
            path.lineTo(x1, y)
        }
        canvas.drawPath(path, strokePaint)

        // What the hand actually did.
        strokePaint.color = Color.WHITE
        strokePaint.strokeWidth = dp(2.2f)
        path.reset()
        prevIdx = -2
        s.samples.forEachIndexed { i, sample ->
            val st = sample.state
            if (!sample.handPresent || st == null) {
                prevIdx = -2
                return@forEachIndexed
            }
            val x = xFor(sample.tMs)
            val y = yForState(st)
            if (i == prevIdx + 1) path.lineTo(x, y) else path.moveTo(x, y)
            prevIdx = i
        }
        canvas.save()
        clip.set(chartLeft, stateTop - dp(4f), chartRight, stateBottom + dp(4f))
        canvas.clipRect(clip)
        canvas.drawPath(path, strokePaint)
        canvas.restore()

        // Missed cues only. At ~45 cues per 30 s round a bar per prompt
        // would read as a solid comb; marking just the misses keeps the eye on
        // the moments that went wrong (each tick spans the cue's
        // centreline→grace window, so a wider tick is a slower miss).
        for (p in s.prompts) {
            if (p.outcome != PromptOutcome.MISSED || p.crossedMs < 0L) continue
            val endMs = if (p.windowEndMs >= p.crossedMs) p.windowEndMs else p.crossedMs
            val x0 = xFor(p.crossedMs)
            val x1 = max(x0 + dp(3f), xFor(endMs))
            val y = yForState(p.required)
            strokePaint.color = RhythmPalette.MISS
            strokePaint.strokeWidth = dp(7f)
            canvas.drawLine(x0, y, x1, y, strokePaint)
        }

        // --- shared time axis ---------------------------------------------
        // Coarser ticks for the longer (whole-session) timeline.
        val tickStepMs = when {
            duration <= 45_000L -> 5_000L
            duration <= 150_000L -> 10_000L
            else -> 30_000L
        }
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = Color.argb(190, 255, 255, 255)
        var t = 0L
        while (t <= duration) {
            val x = xFor(t)
            canvas.drawLine(x, stateBottom, x, stateBottom + dp(5f), axisPaint)
            canvas.drawText("${t / 1000}s", x, stateBottom + dp(17f), textPaint)
            t += tickStepMs
        }
        textPaint.textAlign = Paint.Align.LEFT

        // Legend for the state chart, sharing the top row with the y-axis title
        // (the label band below is taken by the finger names).
        drawLegend(canvas, chartRight, padTop - dp(10f))
    }

    /** Draws the legend right-aligned at [right], laid out left-to-right. */
    private fun drawLegend(canvas: Canvas, right: Float, y: Float) {
        val swatch = dp(10f)
        val gap = dp(5f)
        val between = dp(22f)
        textPaint.textAlign = Paint.Align.LEFT
        val items = listOf(
            RhythmPalette.OPEN_CUE to "game cue",
            Color.WHITE to "your hand",
            RhythmPalette.MISS to "missed cue",
        )
        val total = items.sumOf { (swatch + gap + textPaint.measureText(it.second)).toDouble() }
            .toFloat() + between * (items.size - 1)
        var cx = right - total
        for ((color, label) in items) {
            fillPaint.color = color
            canvas.drawRect(cx, y - swatch, cx + swatch, y, fillPaint)
            textPaint.color = Color.argb(210, 255, 255, 255)
            canvas.drawText(label, cx + swatch + gap, y, textPaint)
            cx += swatch + gap + textPaint.measureText(label) + between
        }
    }

    private fun niceCeil(v: Float): Float = ceil(v * 4f) / 4f

    private fun formatLevel(v: Float): String =
        if (v == v.toInt().toFloat()) v.toInt().toString()
        else String.format(Locale.US, "%.1f", v)
}
