package com.example.phl.activities.eyetrack

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.util.AttributeSet
import android.view.Choreographer
import android.view.View
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Draws the eye tracking test: a dot that moves across the screen along the
 * chosen [pattern], plus a faint guide of the constant path.
 *
 * Animation is driven by [Choreographer] and time only advances while
 * [state] is [State.RUNNING], so the owning activity can [pause] the target
 * (e.g. while the user's face is out of frame) and [resume] it later.
 *
 * All state is read and written on the main thread only.
 */
class EyeTrackingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), Choreographer.FrameCallback {

    enum class State { IDLE, RUNNING, PAUSED, FINISHED }

    var pattern: EyeTrackingPattern = EyeTrackingPattern.CIRCLE
        set(value) {
            field = value
            rebuildGuidePath()
            invalidate()
        }

    var state: State = State.IDLE
        private set

    val isPaused: Boolean
        get() = state == State.PAUSED

    /** Milliseconds of active (unpaused) test time, main thread only. */
    var elapsedMs: Long = 0L
        private set

    var onFinished: (() -> Unit)? = null

    /** Dot color; defaults to amber. */
    var targetColor: Int = Color.parseColor("#FFC107")
        set(value) {
            field = value
            targetPaint.color = value
            invalidate()
        }

    /**
     * Opacity of the guide path (0f..1f); the path itself is white. The
     * instruction-screen preview raises this to 1f so the shape is clearly
     * visible; the live test keeps it faint so the target stands out.
     */
    var guideAlpha: Float = DEFAULT_GUIDE_ALPHA
        set(value) {
            field = value
            pathPaint.alpha = (value.coerceIn(0f, 1f) * 255f).roundToInt()
            invalidate()
        }

    companion object {
        /** Default guide opacity: a faint hint of the constant path. */
        const val DEFAULT_GUIDE_ALPHA = 48f / 255f
    }

    private var durationMs: Long = 0L
    private var progress: Float = 0f
    private var lastFrameMs: Long = 0L
    private var loopActive = false
    private val choreographer = Choreographer.getInstance()

    // Fraction of the screen reserved around the path on each side.
    private val marginFraction = 0.08f
    // Target diameter as a fraction of the smaller screen dimension.
    private val targetFraction = 0.09f

    private val targetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val pathPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(48, 255, 255, 255)
        style = Paint.Style.STROKE
    }
    private val guidePath = Path()

    /** Resets the test and starts the target moving along [pattern]. */
    fun start(durationMs: Long) {
        this.durationMs = durationMs
        elapsedMs = 0L
        progress = 0f
        state = State.RUNNING
        lastFrameMs = SystemClock.uptimeMillis()
        ensureLoop()
        invalidate()
    }

    /** Freezes the target and the test clock. */
    fun pause() {
        if (state != State.RUNNING) return
        state = State.PAUSED
        stopLoop()
        invalidate()
    }

    /** Continues a paused test; the clock does not jump. */
    fun resume() {
        if (state != State.PAUSED) return
        state = State.RUNNING
        lastFrameMs = SystemClock.uptimeMillis()
        ensureLoop()
        invalidate()
    }

    /** Stops the animation and clears the target (e.g. when leaving). */
    fun reset() {
        state = State.IDLE
        progress = 0f
        elapsedMs = 0L
        stopLoop()
        invalidate()
    }

    /**
     * Rebuilds the guide path in pixel space. The path must be mapped onto
     * the screen here (not via a [Canvas.scale] transform in [onDraw]):
     * canvas transforms scale the paint's stroke width too, which would
     * turn the faint guide into a solid blob covering the whole view.
     */
    private fun rebuildGuidePath() {
        guidePath.reset()
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return // onSizeChanged rebuilds once sized

        val padX = w * marginFraction
        val padY = h * marginFraction
        val innerW = w - 2f * padX
        val innerH = h - 2f * padY
        val samples = 240
        for (i in 0..samples) {
            val p = pattern.position(i.toFloat() / samples)
            val x = padX + p.x * innerW
            val y = padY + p.y * innerH
            if (i == 0) guidePath.moveTo(x, y) else guidePath.lineTo(x, y)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        pathPaint.strokeWidth = (min(w, h) * 0.004f).coerceAtLeast(2f)
        rebuildGuidePath()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val padX = w * marginFraction
        val padY = h * marginFraction

        // Faint guide of the constant path (already in pixel space).
        canvas.drawPath(guidePath, pathPaint)

        if (state != State.IDLE) {
            val p = pattern.position(progress)
            val cx = padX + p.x * (w - 2f * padX)
            val cy = padY + p.y * (h - 2f * padY)
            val radius = min(w, h) * targetFraction / 2f
            canvas.drawCircle(cx, cy, radius, targetPaint)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ensureLoop()
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        super.onDetachedFromWindow()
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (state != State.RUNNING) {
            stopLoop()
            return
        }
        val now = SystemClock.uptimeMillis()
        // Clamp dt so a frame gap (e.g. the app was backgrounded) cannot
        // fast-forward the test.
        val dt = (now - lastFrameMs).coerceIn(0L, 100L)
        lastFrameMs = now
        elapsedMs += dt
        progress = (elapsedMs.toFloat() / durationMs).coerceIn(0f, 1f)
        invalidate()

        if (progress >= 1f) {
            state = State.FINISHED
            stopLoop()
            onFinished?.invoke()
            return
        }
        if (isAttachedToWindow()) {
            loopActive = true
            choreographer.postFrameCallback(this)
        } else {
            stopLoop()
        }
    }

    private fun ensureLoop() {
        if (loopActive || state != State.RUNNING || !isAttachedToWindow()) return
        loopActive = true
        choreographer.postFrameCallback(this)
    }

    private fun stopLoop() {
        if (loopActive) {
            loopActive = false
            choreographer.removeFrameCallback(this)
        }
    }
}
