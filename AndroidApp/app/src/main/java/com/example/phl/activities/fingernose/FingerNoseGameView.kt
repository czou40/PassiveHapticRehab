package com.example.phl.activities.fingernose

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * The play area for Finger-to-Nose → Tablet: a single, deliberately large
 * touch target that the patient taps with an index finger.
 *
 * The target is drawn **dimmed** until the nose touch for the trial has
 * registered, then it lights up and jumps to a new random spot. That is the
 * whole "what do I do next" affordance: a dull ring means "nose first", a
 * bright pulsing ring means "tap me". While the patient reaches for their
 * nose, an arc around the target fills as the fingertip closes in, so there is
 * feedback before the touch registers.
 *
 * The view owns nothing but its geometry and touch events; the activity owns
 * the trial state machine and reads [targetX]/[targetY] when a tap arrives.
 */
class FingerNoseGameView(context: Context?, attrs: AttributeSet?) : View(context, attrs) {

    /** Fired on ACTION_DOWN while the target is armed. Coordinates are view-local pixels. */
    var onTargetTapped: ((Float, Float) -> Unit)? = null

    var targetX: Float = 0f
        private set
    var targetY: Float = 0f
        private set

    private val visibleRadiusPx =
        FingerNoseTuning.VISIBLE_RADIUS_DP * resources.displayMetrics.density

    private var armed = false

    /** 0 = fingertip far from the nose, 1 = touching. */
    private var noseProgress = 0f

    /**
     * A rectangle (in this view's coordinates) the target must not be drawn
     * over — the camera preview in the bottom-end corner. Null until the
     * activity has measured it.
     */
    private var avoidRect: RectF? = null

    /** Time until which the "nose touched" flash is drawn. */
    private var flashUntil = 0L

    /** Tap ripple, so a missed/ignored tap still feels acknowledged. */
    private var rippleX = -1f
    private var rippleY = -1f
    private var rippleStart = 0L

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    private val random = Random(SystemClock.uptimeMillis())

    fun reset() {
        armed = false
        noseProgress = 0f
        flashUntil = 0L
        rippleX = -1f
        rippleY = -1f
        if (width > 0 && height > 0) jumpToRandomTarget()
        invalidate()
    }

    /** Lights the target up (or dims it) and repaints. */
    fun setArmed(value: Boolean) {
        if (armed == value) return
        armed = value
        invalidate()
    }

    fun setNoseProgress(fraction: Float) {
        val clamped = fraction.coerceIn(0f, 1f)
        if (kotlin.math.abs(clamped - noseProgress) < 0.01f) return
        noseProgress = clamped
        invalidate()
    }

    /** Green pulse + tick, shown the instant a nose touch registers. */
    fun flashNoseTouch() {
        flashUntil = SystemClock.uptimeMillis() + FLASH_MS
        invalidate()
    }

    /** Keeps the target clear of the camera preview. Pass null for no exclusion. */
    fun setAvoidRect(rect: RectF?) {
        avoidRect = rect
    }

    /** Moves the target to a fresh random spot inside the safe play area. */
    fun jumpToRandomTarget() {
        if (width <= 0 || height <= 0) return
        val density = resources.displayMetrics.density
        val minX = visibleRadiusPx + FingerNoseTuning.TARGET_MARGIN_DP * density
        val maxX = width - visibleRadiusPx - FingerNoseTuning.TARGET_MARGIN_DP * density
        val minY = visibleRadiusPx + FingerNoseTuning.TARGET_TOP_INSET_DP * density
        val maxY = height - visibleRadiusPx - FingerNoseTuning.TARGET_BOTTOM_INSET_DP * density
        // Fall back to the middle if the safe area collapsed (very small view).
        val loX = if (maxX > minX) minX else width / 2f
        val hiX = if (maxX > minX) maxX else width / 2f
        val loY = if (maxY > minY) minY else height / 2f
        val hiY = if (maxY > minY) maxY else height / 2f

        val avoid = avoidRect
        if (avoid == null) {
            targetX = loX + random.nextFloat() * (hiX - loX)
            targetY = loY + random.nextFloat() * (hiY - loY)
            invalidate()
            return
        }

        val gap = TARGET_GAP_DP * density
        // Rejection-sample a spot clear of the preview. The preview only
        // covers one corner, so a handful of tries is reliably enough; if
        // every try lands on it (a very small view) fall back to a
        // deterministic spot above the preview, or beside it.
        repeat(MAX_PLACEMENT_ATTEMPTS) {
            val x = loX + random.nextFloat() * (hiX - loX)
            val y = loY + random.nextFloat() * (hiY - loY)
            if (!overlapsAvoidRect(x, y, avoid, gap)) {
                targetX = x
                targetY = y
                invalidate()
                return
            }
        }

        val aboveY = avoid.top - gap - visibleRadiusPx
        if (aboveY >= loY) {
            targetX = loX + random.nextFloat() * (hiX - loX)
            targetY = aboveY
        } else {
            targetX = (avoid.left - gap - visibleRadiusPx).coerceIn(loX, hiX)
            targetY = loY + random.nextFloat() * (hiY - loY)
        }
        invalidate()
    }

    /** Circle-vs-rectangle test, using the target's bounding box (conservative). */
    private fun overlapsAvoidRect(x: Float, y: Float, rect: RectF, gap: Float): Boolean =
        x + visibleRadiusPx > rect.left - gap &&
            x - visibleRadiusPx < rect.right + gap &&
            y + visibleRadiusPx > rect.top - gap &&
            y - visibleRadiusPx < rect.bottom + gap

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (oldw != w || oldh != h) jumpToRandomTarget()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (armed) {
                    rippleX = event.x
                    rippleY = event.y
                    rippleStart = SystemClock.uptimeMillis()
                    invalidate()
                    onTargetTapped?.invoke(event.x, event.y)
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> return true
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = SystemClock.uptimeMillis()

        // Pulse when armed, so "tap me" reads at a glance.
        val pulse = if (armed) 1f + 0.04f * sin(now / 220.0).toFloat() else 1f
        val radius = visibleRadiusPx * pulse
        drawTarget(canvas, now, radius)
        drawNoseProgress(canvas, radius)
        drawFlash(canvas, now, radius)
        drawRipple(canvas, now)

        if (armed || now < flashUntil || now - rippleStart < RIPPLE_MS) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawTarget(canvas: Canvas, now: Long, radius: Float) {
        if (armed) {
            paint.shader = RadialGradient(
                targetX, targetY, radius * 1.5f,
                intArrayOf(0x66FFC167, 0x00FFC167),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawCircle(targetX, targetY, radius * 1.5f, paint)
            paint.shader = null

            paint.style = Paint.Style.FILL
            paint.color = 0x33FFC167
            canvas.drawCircle(targetX, targetY, radius, paint)

            stroke.color = FingerNosePalette.ARMED
            stroke.strokeWidth = 7f * resources.displayMetrics.density
            canvas.drawCircle(targetX, targetY, radius, stroke)
        } else {
            // Deprioritised: dim, flat, no glow — the patient should be
            // looking at their nose, not at this.
            paint.style = Paint.Style.FILL
            paint.color = 0x14FFFFFF
            canvas.drawCircle(targetX, targetY, radius, paint)

            stroke.color = FingerNosePalette.DIM
            stroke.strokeWidth = 3f * resources.displayMetrics.density
            stroke.pathEffect = android.graphics.DashPathEffect(
                floatArrayOf(14f, 12f), 0f
            )
            canvas.drawCircle(targetX, targetY, radius, stroke)
            stroke.pathEffect = null
        }

        // Small aiming point in the middle (the scored ideal radius is never
        // drawn during play).
        paint.style = Paint.Style.FILL
        paint.color = if (armed) Color.WHITE else 0x55FFFFFF
        canvas.drawCircle(targetX, targetY, 7f * resources.displayMetrics.density, paint)

        // A little "tap" glyph inside the ring while armed.
        if (armed) {
            val d = resources.displayMetrics.density
            val tick = Path().apply {
                moveTo(targetX - 16f * d, targetY - 2f * d)
                lineTo(targetX - 4f * d, targetY + 14f * d)
                lineTo(targetX + 18f * d, targetY - 16f * d)
            }
            stroke.color = 0xFFFFF3D6.toInt()
            stroke.strokeWidth = 6f * d
            stroke.strokeCap = Paint.Cap.ROUND
            canvas.drawPath(tick, stroke)
            stroke.strokeCap = Paint.Cap.BUTT
        }
    }

    /** Arc that fills as the fingertip closes on the nose (before the finger is dimmed out). */
    private fun drawNoseProgress(canvas: Canvas, radius: Float) {
        if (armed || noseProgress <= 0.02f) return
        val d = resources.displayMetrics.density
        val rect = android.graphics.RectF(
            targetX - radius - 12f * d,
            targetY - radius - 12f * d,
            targetX + radius + 12f * d,
            targetY + radius + 12f * d,
        )
        stroke.color = 0x33FFFFFF
        stroke.strokeWidth = 8f * d
        canvas.drawArc(rect, 0f, 360f, false, stroke)

        val blend = noseProgress
        val color = Color.rgb(
            (0xEF + (0x66 - 0xEF) * blend).toInt().coerceIn(0, 255),
            (0x53 + (0xBB - 0x53) * blend).toInt().coerceIn(0, 255),
            (0x50 + (0x6A - 0x50) * blend).toInt().coerceIn(0, 255),
        )
        stroke.color = color
        stroke.strokeWidth = 8f * d
        canvas.drawArc(rect, -90f, 360f * blend, false, stroke)
    }

    private fun drawFlash(canvas: Canvas, now: Long, radius: Float) {
        if (now >= flashUntil) return
        val t = 1f - (flashUntil - now) / FLASH_MS.toFloat()
        val d = resources.displayMetrics.density
        stroke.color = Color.argb(
            (220 * (1f - t)).toInt().coerceIn(0, 255), 0x66, 0xBB, 0x6A
        )
        stroke.strokeWidth = (10f + 18f * t) * d
        canvas.drawCircle(targetX, targetY, radius + 26f * d * t, stroke)

        val tick = Path().apply {
            moveTo(targetX - 22f * d, targetY - 4f * d)
            lineTo(targetX - 6f * d, targetY + 16f * d)
            lineTo(targetX + 24f * d, targetY - 20f * d)
        }
        stroke.color = Color.argb(
            (255 * (1f - t)).toInt().coerceIn(0, 255), 0xE8, 0xF5, 0xE9
        )
        stroke.strokeWidth = 10f * d
        stroke.strokeCap = Paint.Cap.ROUND
        canvas.drawPath(tick, stroke)
        stroke.strokeCap = Paint.Cap.BUTT
    }

    private fun drawRipple(canvas: Canvas, now: Long) {
        if (rippleX < 0f) return
        val elapsed = now - rippleStart
        if (elapsed >= RIPPLE_MS) {
            rippleX = -1f
            return
        }
        val t = elapsed / RIPPLE_MS.toFloat()
        val d = resources.displayMetrics.density
        stroke.color = Color.argb(
            (200 * (1f - t)).toInt().coerceIn(0, 255), 255, 255, 255
        )
        stroke.strokeWidth = 5f * d
        canvas.drawCircle(rippleX, rippleY, min(60f * d, 60f * d * t + 6f * d), stroke)
    }

    private companion object {
        const val FLASH_MS = 750L
        const val RIPPLE_MS = 450L

        /** Clearance kept between the target edge and the camera preview. */
        const val TARGET_GAP_DP = 16f

        /** How many re-rolls before falling back to a fixed clear spot. */
        const val MAX_PLACEMENT_ATTEMPTS = 40
    }
}
