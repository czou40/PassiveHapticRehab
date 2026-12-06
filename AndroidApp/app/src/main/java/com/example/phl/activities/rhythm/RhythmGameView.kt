package com.example.phl.activities.rhythm

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.util.AttributeSet
import android.view.Choreographer
import android.view.View
import androidx.appcompat.content.res.AppCompatResources
import com.example.phl.R
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Draws one finger round of Finger Tapping Rhythm: the horizontal line with
 * the arrow pointing at its middle, the icons sliding in from the left, and
 * the hit/miss feedback.
 *
 * One instance runs **one finger's round** ([start] takes the [Finger]); the
 * activity re-starts it for each round and stitches the rounds together on a
 * single play clock via [clockOffsetMs], so the results graph can treat the
 * whole session as one timeline.
 *
 * The cue speed is **adaptive, not timed**: the round starts at
 * [RhythmTuning.START_INTERVAL_S] between cues and only speeds up as cues are
 * answered correctly (see [level] / [RhythmTuning.levelAfterCue]), so the clock
 * never changes the difficulty.
 *
 * Animation is driven by [Choreographer]; the clock only advances while
 * [state] is [State.RUNNING], so the activity can [pause] the round (icons
 * freeze, timer stops) while the hand is out of frame and [resume] it later.
 * All state is read and written on the main thread only.
 */
class RhythmGameView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr), Choreographer.FrameCallback {

    enum class State { IDLE, RUNNING, PAUSED, FINISHED }

    var state: State = State.IDLE
        private set

    val isPaused: Boolean
        get() = state == State.PAUSED

    /** Finger this round is training; fixed for the whole round. */
    var finger: Finger = Finger.INDEX
        private set

    /**
     * Play-clock time (ms) of this round's start — [RhythmTuning.blockStartMs]
     * for the block index. All prompt timestamps and [elapsedMs] are on this
     * shared session clock.
     */
    var clockOffsetMs: Long = 0L
        private set

    /** Comparable end-of-round behavior for the timer readout. */
    var durationMs: Long = RhythmTuning.ROUND_DURATION_MS
        private set

    /** Milliseconds of active round time (resets each round); main thread only. */
    var localElapsedMs: Long = 0L
        private set

    /** Session play-clock time (ms): [clockOffsetMs] + [localElapsedMs]. */
    val elapsedMs: Long
        get() = clockOffsetMs + localElapsedMs

    /**
     * Adaptive performance level 0f..1f driving the cue speed. Starts at 0 in
     * every round (so each finger is tested from the same baseline) and moves
     * only when a cue is resolved — see [RhythmTuning.levelAfterCue].
     */
    var level: Float = 0f
        private set

    /** Current seconds between cues, for HUD / round-summary readouts. */
    val cueIntervalS: Float
        get() = RhythmTuning.intervalSecondsForLevel(level)

    /** Fired once when the round clock reaches [durationMs]. */
    var onFinished: (() -> Unit)? = null

    /** Fired the moment a prompt is resolved (for the HUD bookkeeping). */
    var onPromptResolved: ((Prompt) -> Unit)? = null

    /** The prompt schedule for this round, oldest first. */
    val prompts = ArrayList<Prompt>()

    /**
     * The debounced state the patient's finger is currently in, as reported by
     * the hand tracker; null when no hand is being tracked.
     */
    var achievedState: RequiredState? = null
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /** The oldest prompt still waiting to reach the line (HUD "next cue"). */
    val nextPendingPrompt: Prompt?
        get() = prompts.firstOrNull { it.outcome == PromptOutcome.PENDING && it.crossedMs < 0 }

    // --- paints / drawables ------------------------------------------------

    private val density = resources.displayMetrics.density

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(200, 255, 255, 255)
    }
    private val gracePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(235, 255, 193, 103)
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(230, 255, 255, 255)
    }
    private val matchRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = RhythmPalette.MATCH
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.DEFAULT_BOLD
    }

    /**
     * "Closed" cue artwork: the finger tapping the thumb, one drawable per
     * finger (Game 5's assets). "Open" is the open-palm illustration used as
     * the hand-position guidance over the camera preview.
     */
    private val tapIcons: Map<Finger, Drawable?> = RhythmTuning.FINGERS.associateWith { finger ->
        AppCompatResources.getDrawable(context, finger.tapIconRes)
    }
    private val openIcon: Drawable? =
        AppCompatResources.getDrawable(context, R.drawable.hand_outstretched)

    private val arrowPath = Path()

    /** Ring + check/cross for a resolved cue, tinted per outcome in onDraw. */
    private val feedbackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private class FeedbackMarker(
        val x: Float,
        val clockMs: Long,
        val correct: Boolean,
    )

    private val feedback = ArrayList<FeedbackMarker>()

    private var lastFrameMs = 0L
    private var loopActive = false
    private val choreographer = Choreographer.getInstance()

    private var nextPromptId = 0
    private var lastCueState: RequiredState? = null

    // --- public controls ---------------------------------------------------

    /**
     * Resets and starts one finger round. The round's speed is *adaptive*: it
     * begins at [RhythmTuning.START_INTERVAL_S] between cues and only speeds up
     * as cues are answered correctly, so nothing here is driven by the clock.
     *
     * @param finger        the finger this round trains (fixed for the round).
     * @param clockOffsetMs play-clock time of the round's first frame.
     * @param durationMs    round length ([RhythmTuning.ROUND_DURATION_MS]).
     */
    fun start(
        finger: Finger,
        clockOffsetMs: Long,
        durationMs: Long = RhythmTuning.ROUND_DURATION_MS,
    ) {
        this.finger = finger
        this.clockOffsetMs = clockOffsetMs
        this.durationMs = durationMs
        localElapsedMs = 0L
        level = 0f
        prompts.clear()
        feedback.clear()
        nextPromptId = 0
        lastCueState = null
        achievedState = null
        // Spawn the first cue immediately so the line is never empty.
        if (width > 0) prompts.add(newPrompt(spawnX()))
        state = State.RUNNING
        lastFrameMs = SystemClock.uptimeMillis()
        ensureLoop()
        invalidate()
    }

    /** Freezes the icons and the round clock. */
    fun pause() {
        if (state != State.RUNNING) return
        state = State.PAUSED
        stopLoop()
        invalidate()
    }

    /** Continues a paused round; the clock does not jump. */
    fun resume() {
        if (state != State.PAUSED) return
        state = State.RUNNING
        lastFrameMs = SystemClock.uptimeMillis()
        ensureLoop()
        invalidate()
    }

    /** Stops the animation and clears the board (e.g. when leaving). */
    fun reset() {
        state = State.IDLE
        localElapsedMs = 0L
        clockOffsetMs = 0L
        prompts.clear()
        feedback.clear()
        nextPromptId = 0
        lastCueState = null
        achievedState = null
        stopLoop()
        invalidate()
    }

    // --- frame loop --------------------------------------------------------

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ensureLoop()
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        linePaint.strokeWidth = dp(3.5f)
        gracePaint.strokeWidth = dp(7f)
        matchRingPaint.strokeWidth = dp(4f)
        feedbackPaint.strokeWidth = dp(5f)
        labelPaint.textSize = dp(26f)
        invalidate()
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (state != State.RUNNING) {
            stopLoop()
            return
        }
        val now = SystemClock.uptimeMillis()
        // Clamp dt so a stalled frame (e.g. the activity was backgrounded)
        // cannot fast-forward the round.
        val dt = (now - lastFrameMs).coerceIn(0L, 100L)
        lastFrameMs = now
        localElapsedMs += dt
        step(dt)
        invalidate()

        if (localElapsedMs >= durationMs) {
            finishRun()
            return
        }
        if (isAttachedToWindow()) {
            loopActive = true
            choreographer.postFrameCallback(this)
        } else {
            stopLoop()
        }
    }

    /**
     * Advances the icons by [dtMs] and resolves prompts. Uniform spacing is
     * maintained *by distance* (a new icon spawns once the newest has moved a
     * full [RhythmTuning.ICON_SPACING_FRAC] clear of the spawn point), which
     * keeps the gap constant even though the speed ramps up.
     */
    private fun step(dtMs: Long) {
        val w = width.toFloat()
        if (w <= 0f) return

        val dx = speedPxPerMs(w) * dtMs

        val spacingPx = w * RhythmTuning.ICON_SPACING_FRAC
        val newest = prompts.lastOrNull()
        if (newest == null || newest.x - spawnX() >= spacingPx) {
            prompts.add(newPrompt(spawnX()))
        }

        val centreX = w * 0.5f
        val graceEndX = centreX + w * RhythmTuning.GRACE_FRAC
        val clock = elapsedMs

        for (p in prompts) {
            p.x += dx

            // 1) The icon reached the line: the intended moment to have matched.
            if (p.outcome == PromptOutcome.PENDING && p.crossedMs < 0L && p.x >= centreX) {
                p.crossedMs = clock
                if (achievedState == p.required) {
                    p.matchedAtCrossing = true
                    resolve(p, correct = true)
                }
            }

            // 2) Still inside the 5% grace window and now matching: counts.
            if (p.outcome == PromptOutcome.PENDING && p.crossedMs >= 0L &&
                p.x <= graceEndX && achievedState == p.required
            ) {
                resolve(p, correct = true)
            }

            // 3) The window closed. Recorded for *every* prompt (matched ones
            //    included) so the results graph can draw the full opportunity.
            if (p.windowEndMs < 0L && p.crossedMs >= 0L && p.x > graceEndX) {
                p.windowEndMs = clock
                if (p.outcome == PromptOutcome.PENDING) resolve(p, correct = false)
            }
        }

        // Note: resolved prompts are deliberately kept in [prompts] — the
        // activity scores the round from this list and the results graph needs
        // every outcome. Off-screen icons are skipped when drawn.
        feedback.removeAll { clock - it.clockMs > FEEDBACK_MS }
    }

    private fun resolve(p: Prompt, correct: Boolean) {
        p.outcome = if (correct) PromptOutcome.CORRECT else PromptOutcome.MISSED
        p.resolvedMs = elapsedMs
        if (correct) p.reactionMs = (elapsedMs - p.crossedMs).coerceAtLeast(0L)
        // The only thing that changes the cue speed: answering a cue.
        level = RhythmTuning.levelAfterCue(level, correct)
        feedback.add(FeedbackMarker(p.x, elapsedMs, correct))
        onPromptResolved?.invoke(p)
        invalidate()
    }

    private fun finishRun() {
        localElapsedMs = durationMs
        val clock = elapsedMs
        val unfair = ArrayList<Prompt>()
        for (p in prompts) {
            if (p.outcome != PromptOutcome.PENDING) continue
            if (p.crossedMs < 0L || clock - p.crossedMs < FAIR_WINDOW_MS) {
                // Never reached the line, or the round ended inside its grace
                // window: drop it rather than count a cue the patient had no
                // opportunity to answer.
                unfair.add(p)
            } else {
                p.outcome = PromptOutcome.MISSED
                p.resolvedMs = clock
                if (p.windowEndMs < 0L) p.windowEndMs = clock
            }
        }
        prompts.removeAll(unfair)
        state = State.FINISHED
        stopLoop()
        invalidate()
        onFinished?.invoke()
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

    // --- geometry ----------------------------------------------------------

    /**
     * Pixels per millisecond for the current frame. Driven by [level] rather
     * than by the clock, so the speed is flat between cues and a patient who is
     * struggling is never rushed.
     */
    private fun speedPxPerMs(w: Float): Float =
        (w * RhythmTuning.ICON_SPACING_FRAC) / (cueIntervalS * 1000f)

    private fun iconSizePx(): Float = max(height * 0.20f, dp(56f))

    private fun spawnX(): Float = -iconSizePx()

    private fun dp(v: Float): Float = v * density

    /**
     * Builds the next prompt. Every cue in a round belongs to the round's
     * finger, and each round starts with a *closed* cue (tap the finger to the
     * thumb) and then alternates, so the patient taps first — matching the
     * other finger test.
     */
    private fun newPrompt(x: Float): Prompt {
        val required = if (lastCueState == RequiredState.CLOSED) {
            RequiredState.OPEN
        } else {
            RequiredState.CLOSED
        }
        lastCueState = required
        return Prompt(nextPromptId++, finger, required, elapsedMs, x)
    }

    // --- drawing -----------------------------------------------------------

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // The line and its arrow are only shown during a round; the
        // instruction overlay draws its own illustration.
        if (state == State.IDLE) return

        val centreY = h * 0.5f
        val centreX = w * 0.5f
        val left = w * 0.04f
        val right = w * 0.96f
        val graceEndX = centreX + w * RhythmTuning.GRACE_FRAC

        // The line, then the brighter 5%-grace segment just past the middle.
        canvas.drawLine(left, centreY, right, centreY, linePaint)
        canvas.drawLine(centreX, centreY, graceEndX, centreY, gracePaint)

        // Arrow pointing down at the middle of the line. Its tip stops just
        // above the icon band so a passing icon cannot hide the target.
        val iconSize = iconSizePx()
        drawCentreArrow(canvas, centreX, centreY, iconSize)

        // Icons (oldest first, so newer cues draw on top).
        for (p in prompts) {
            if (p.outcome != PromptOutcome.PENDING && p.x > right + iconSize) continue

            val closed = p.required == RequiredState.CLOSED
            val cueColor = if (closed) RhythmPalette.CLOSED_CUE else RhythmPalette.OPEN_CUE
            val icon = if (closed) tapIcons[p.finger] else openIcon

            // Live cue: ring the icon the patient is currently matching.
            // Temporarily switched off (the green/red hit/miss rings below are
            // untouched) — flip [MATCH_RING_VISIBLE] back on to restore it.
            if (MATCH_RING_VISIBLE && p.outcome == PromptOutcome.PENDING &&
                achievedState == p.required
            ) {
                canvas.drawCircle(p.x, centreY, iconSize * 0.68f, matchRingPaint)
            }

            drawFitted(canvas, icon, p.x, centreY, iconSize)

            labelPaint.color = cueColor
            canvas.drawText(
                if (closed) "TAP" else "OPEN",
                p.x,
                centreY + iconSize * 0.5f + dp(30f),
                labelPaint,
            )
        }

        // Hit / miss feedback, fading out.
        for (marker in feedback) {
            val age = elapsedMs - marker.clockMs
            val t = (age.toFloat() / FEEDBACK_MS).coerceIn(0f, 1f)
            val alpha = ((1f - t) * 255f).toInt().coerceIn(0, 255)
            feedbackPaint.color = if (marker.correct) RhythmPalette.CORRECT else RhythmPalette.MISS
            feedbackPaint.alpha = alpha
            val radius = iconSize * (0.68f + 0.30f * t)
            canvas.drawCircle(marker.x, centreY, radius, feedbackPaint)

            // Check mark or cross inside the ring.
            val cx = marker.x
            val cy = centreY
            val s = iconSize * 0.22f
            if (marker.correct) {
                canvas.drawLine(cx - s, cy + s * 0.1f, cx - s * 0.15f, cy + s * 0.85f, feedbackPaint)
                canvas.drawLine(cx - s * 0.15f, cy + s * 0.85f, cx + s * 1.1f, cy - s * 0.7f, feedbackPaint)
            } else {
                canvas.drawLine(cx - s, cy - s, cx + s, cy + s, feedbackPaint)
                canvas.drawLine(cx + s, cy - s, cx - s, cy + s, feedbackPaint)
            }
        }
    }

    /**
     * Draws [drawable] centred on ([cx], [cy]) fitted inside a [box]-sized
     * square, preserving its aspect ratio — the cue artwork is a mix of square
     * vectors (finger taps) and a tall open-palm bitmap.
     */
    private fun drawFitted(
        canvas: Canvas,
        drawable: Drawable?,
        cx: Float,
        cy: Float,
        box: Float,
    ) {
        drawable ?: return
        val iw = drawable.intrinsicWidth.takeIf { it > 0 } ?: box.toInt()
        val ih = drawable.intrinsicHeight.takeIf { it > 0 } ?: box.toInt()
        val scale = min(box / iw, box / ih)
        val halfW = iw * scale / 2f
        val halfH = ih * scale / 2f
        drawable.setBounds(
            (cx - halfW).toInt(),
            (cy - halfH).toInt(),
            (cx + halfW).toInt(),
            (cy + halfH).toInt(),
        )
        drawable.draw(canvas)
    }

    /** A downward arrow above the line: a short shaft plus a solid head. */
    private fun drawCentreArrow(
        canvas: Canvas,
        centreX: Float,
        centreY: Float,
        iconSize: Float,
    ) {
        val headHalf = dp(20f)
        val headHeight = dp(26f)
        val shaftTop = dp(84f)
        val tipY = centreY - iconSize * 0.52f

        arrowPath.reset()
        arrowPath.moveTo(centreX, tipY)
        arrowPath.lineTo(centreX - headHalf, tipY - headHeight)
        arrowPath.lineTo(centreX - headHalf * 0.36f, tipY - headHeight)
        arrowPath.lineTo(centreX - headHalf * 0.36f, tipY - shaftTop)
        arrowPath.lineTo(centreX + headHalf * 0.36f, tipY - shaftTop)
        arrowPath.lineTo(centreX + headHalf * 0.36f, tipY - headHeight)
        arrowPath.lineTo(centreX + headHalf, tipY - headHeight)
        arrowPath.close()
        canvas.drawPath(arrowPath, arrowPaint)
    }

    companion object {
        /** How long a hit/miss mark is drawn for. */
        private const val FEEDBACK_MS = 650L

        /**
         * White ring drawn around a cue while the patient is currently matching
         * it. Temporarily off; kept as a switch so it is trivial to bring back.
         * The green/red hit/miss rings are separate and always shown.
         */
        private const val MATCH_RING_VISIBLE = false

        /**
         * A crossing in the last stretch of a round may be cut off by the end
         * of the round, so those prompts are dropped, not scored as misses.
         * Comfortably longer than the widest grace window (~200 ms).
         */
        private const val FAIR_WINDOW_MS = 250L
    }
}
