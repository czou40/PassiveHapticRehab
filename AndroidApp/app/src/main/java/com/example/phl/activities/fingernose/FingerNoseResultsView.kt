package com.example.phl.activities.fingernose

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * Results plot for the finger-to-nose test: a top-down view of the touch
 * target with one dot per tap, positioned by how far and in which direction
 * the tap landed from the target centre.
 *
 * Rings are drawn at the visible target radius (dashed, where the patient was
 * aiming) and at the hidden ideal radius (solid, the accuracy threshold). The
 * plot is what makes the "big target, measured accuracy" split legible: a
 * scatter tight around the middle is a well-controlled reach; dots spread to
 * the dashed ring are on-target-but-imprecise.
 */
class FingerNoseResultsView(context: Context?, attrs: AttributeSet?) : View(context, attrs) {

    private var session: FingerNoseSession? = null

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFB2DFDB.toInt()
        textSize = 26f
    }

    fun setSession(value: FingerNoseSession?) {
        session = value
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val s = session ?: return
        if (s.visibleRadiusPx <= 0f) return

        val cx = width / 2f
        val cy = height / 2f - 12f
        // Fit the visible target with a little head-room for dots that miss.
        val scale = (min(width, height) * 0.40f) / s.visibleRadiusPx

        ringPaint.color = 0xFF8DE1D0.toInt()
        ringPaint.strokeWidth = 3f
        ringPaint.pathEffect = DashPathEffect(floatArrayOf(16f, 12f), 0f)
        canvas.drawCircle(cx, cy, s.visibleRadiusPx * scale, ringPaint)
        ringPaint.pathEffect = null

        ringPaint.color = 0xFF66BB6A.toInt()
        ringPaint.strokeWidth = 5f
        canvas.drawCircle(cx, cy, s.idealRadiusPx * scale, ringPaint)

        ringPaint.color = 0x66FFFFFF
        ringPaint.strokeWidth = 2f
        canvas.drawLine(cx - 18f, cy, cx + 18f, cy, ringPaint)
        canvas.drawLine(cx, cy - 18f, cx, cy + 18f, ringPaint)

        s.trials.forEach { trial ->
            val dx = (trial.tapX - trial.targetX) * scale
            val dy = (trial.tapY - trial.targetY) * scale
            dotPaint.color = FingerNosePalette.handColor(trial.side)
            canvas.drawCircle(cx + dx, cy + dy, 12f, dotPaint)
            labelPaint.color = Color.WHITE
            canvas.drawText("${trial.index + 1}", cx + dx + 16f, cy + dy + 9f, labelPaint)
        }

        labelPaint.color = 0xFFB2DFDB.toInt()
        labelPaint.textSize = 26f
        canvas.drawText(
            "dashed = target edge   ·   green = on-target",
            24f, height - 18f, labelPaint,
        )
    }
}
