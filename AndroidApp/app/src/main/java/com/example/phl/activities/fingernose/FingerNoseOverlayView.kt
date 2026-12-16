package com.example.phl.activities.fingernose

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.example.phl.R
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import kotlin.math.max
import kotlin.math.min

/**
 * Camera-preview overlay for the finger-to-nose test.
 *
 * Draws the hand skeleton (like [com.example.phl.views.HandLandmarkerOverlayView])
 * and, on top, the pose model's nose and eye landmarks plus the nose→index-finger
 * line. The line turns green the moment the gap is inside the nose-touch
 * threshold, which makes the threshold itself visible while it is being tuned
 * on device.
 *
 * The hand and the face come from two different MediaPipe tasks on two
 * different frames, so they are fed in separately and simply drawn together in
 * whichever normalised image space each one arrived in.
 */
class FingerNoseOverlayView(context: Context?, attrs: AttributeSet?) :
    View(context, attrs) {

    private var handResult: HandLandmarkerResult? = null
    private var nose: FloatArray? = null
    private var eyeL: FloatArray? = null
    private var eyeR: FloatArray? = null
    private var touching = false

    private var scaleFactor = 1f
    private var imageWidth = 1
    private var imageHeight = 1

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context!!, R.color.mp_color_primary)
        strokeWidth = LANDMARK_STROKE_WIDTH
        style = Paint.Style.STROKE
    }
    private val pointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.YELLOW
        strokeWidth = LANDMARK_STROKE_WIDTH
        style = Paint.Style.FILL
    }
    private val nosePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF8A65.toInt()
        strokeWidth = LANDMARK_STROKE_WIDTH
        style = Paint.Style.FILL
    }
    private val gapPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = LANDMARK_STROKE_WIDTH
        style = Paint.Style.STROKE
    }

    fun clear() {
        handResult = null
        nose = null
        eyeL = null
        eyeR = null
        invalidate()
    }

    fun setHandResults(
        result: HandLandmarkerResult,
        imageHeight: Int,
        imageWidth: Int,
        runningMode: RunningMode = RunningMode.LIVE_STREAM,
    ) {
        handResult = result
        this.imageHeight = imageHeight
        this.imageWidth = imageWidth
        scaleFactor = when (runningMode) {
            RunningMode.IMAGE, RunningMode.VIDEO ->
                min(width * 1f / imageWidth, height * 1f / imageHeight)

            RunningMode.LIVE_STREAM ->
                // PreviewView is FILL_START, so scale up to match what is shown.
                max(width * 1f / imageWidth, height * 1f / imageHeight)
        }
        invalidate()
    }

    /** [n]ose / [l]eft eye / [r]ight eye are normalised image coordinates. */
    fun setFace(n: FloatArray?, l: FloatArray?, r: FloatArray?, isTouching: Boolean) {
        nose = n
        eyeL = l
        eyeR = r
        touching = isTouching
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = imageWidth * scaleFactor
        val h = imageHeight * scaleFactor

        handResult?.let { result ->
            result.landmarks().forEach { hand ->
                hand.forEach { lm ->
                    canvas.drawPoint(lm.x() * w, lm.y() * h, pointPaint)
                }
                HandLandmarker.HAND_CONNECTIONS.forEach { connection ->
                    if (connection == null) return@forEach
                    val start = hand.getOrNull(connection.start()) ?: return@forEach
                    val end = hand.getOrNull(connection.end()) ?: return@forEach
                    canvas.drawLine(
                        start.x() * w, start.y() * h,
                        end.x() * w, end.y() * h,
                        linePaint,
                    )
                }
            }
        }

        val n = nose ?: return
        val nx = n[0] * w
        val ny = n[1] * h

        eyeL?.let { l -> eyeR?.let { r ->
            canvas.drawLine(l[0] * w, l[1] * h, r[0] * w, r[1] * h, pointPaint)
        } }

        // The nose→index-finger line: the thing the touch threshold measures.
        val tip = handResult?.landmarks()?.firstOrNull()?.getOrNull(INDEX_TIP)
        if (tip != null) {
            gapPaint.color = if (touching) 0xFF66BB6A.toInt() else 0xCCFFFFFF.toInt()
            canvas.drawLine(nx, ny, tip.x() * w, tip.y() * h, gapPaint)
        }

        canvas.drawCircle(nx, ny, LANDMARK_STROKE_WIDTH * 1.1f, nosePaint)
    }

    private companion object {
        const val LANDMARK_STROKE_WIDTH = 6f
        const val INDEX_TIP = 8
    }
}
