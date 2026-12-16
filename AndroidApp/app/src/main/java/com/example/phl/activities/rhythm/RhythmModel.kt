package com.example.phl.activities.rhythm

import com.example.phl.R
import kotlin.math.abs
import kotlin.math.pow

/**
 * Finger Tapping **Rhythm** — model and tuning constants.
 *
 * The patient watches a line across the middle of the screen. Icons slide in
 * from the left, alternating between a "closed" (fist) and an "open" (spread
 * hand) cue. When an icon reaches the centreline the named finger must already
 * be in that state with the thumb: tapped to the thumb tip for *closed*, or
 * fully extended away from it for *open*. The patient is tracked with the
 * front camera (MediaPipe hand landmarks, the same pipeline the other games
 * use) and the results screen shows the measured thumb–finger distance over
 * time, lined up with what the game asked for.
 *
 * Four sequential blocks (index → middle → ring → pinky, 7.5 s each), and the
 * icons accelerate over the 30 s run.
 */

/**
 * Colours shared by the game view, the results graph and the instruction
 * overlay, so a cue always reads the same way.
 */
object RhythmPalette {
    /** "Closed" cue (fist) — the app's amber. */
    val CLOSED_CUE: Int = 0xFFFFC167.toInt()

    /** "Open" cue (spread hand) — light teal. */
    val OPEN_CUE: Int = 0xFF7FD1C0.toInt()

    /** Ring drawn around an icon the patient is currently matching. */
    val MATCH: Int = 0xFFFFFFFF.toInt()

    /** A prompt the patient matched in time. */
    val CORRECT: Int = 0xFF66BB6A.toInt()

    /** A prompt the patient missed. */
    val MISS: Int = 0xFFEF5350.toInt()

    /** Band/label colour for each finger block in the results graph. */
    fun fingerColor(finger: Finger): Int = when (finger) {
        Finger.INDEX -> 0xFF7FD1C0.toInt()
        Finger.MIDDLE -> 0xFFFFC167.toInt()
        Finger.RING -> 0xFF9FA8DA.toInt()
        Finger.PINKY -> 0xFFF48FB1.toInt()
    }
}

/** Which finger the current block asks the patient to move. */
enum class Finger(
    /** Clinician-facing name shown in the HUD and on the between-round screens. */
    val label: String,
    /** Short name for compact labels (results legend). */
    val shortLabel: String,
    /** MediaPipe hand-landmark index of this fingertip. */
    val tipIndex: Int,
    /** "Closed" cue artwork: this finger tapping the thumb (from the Game 5 set). */
    val tapIconRes: Int,
) {
    INDEX("Index finger", "Index", 8, R.drawable.finger_tap_index),
    MIDDLE("Middle finger", "Middle", 12, R.drawable.finger_tap_middle),
    RING("Ring finger", "Ring", 16, R.drawable.finger_tap_ring),
    PINKY("Pinky finger", "Pinkie", 20, R.drawable.finger_tap_pinky),
}

/** MediaPipe hand-landmark index of the thumb tip (the other end of the measured gap). */
const val THUMB_TIP_INDEX = 4

/** MediaPipe hand-landmark index of the wrist (hand-size reference for normalisation). */
const val WRIST_INDEX = 0

/** MediaPipe hand-landmark index of the middle-finger MCP joint (hand-size reference). */
const val MIDDLE_MCP_INDEX = 9

/**
 * The state a finger must be in when the icon reaches the centreline.
 * Deliberately *not* named `FingerState` on the tracker side — this is what the
 * game asks for, while [com.example.phl.activities.rhythm.RhythmGameView.achievedState]
 * is what the patient actually did.
 */
enum class RequiredState(val label: String) {
    /** Finger tapped to the thumb tip (thumb–finger distance below [RhythmTuning.CLOSED_BELOW]). */
    CLOSED("Closed"),

    /** Finger extended away from the thumb (distance above [RhythmTuning.OPEN_ABOVE]). */
    OPEN("Open"),
}

/** How a single icon prompt ended. */
enum class PromptOutcome { PENDING, CORRECT, MISSED }

/**
 * One icon: what the game asked for, when it reached the line, and how the
 * patient did. Pixel positions ([x]) are owned by [RhythmGameView]; everything
 * else is timing/outcome.
 */
class Prompt(
    val id: Int,
    val finger: Finger,
    val required: RequiredState,
    /** Test-clock time (ms) at which the icon spawned off the left edge. */
    val spawnMs: Long,
    /** Pixel x of the icon when it spawned. */
    var x: Float,
) {
    /** Test-clock time (ms) the icon reached the centreline; -1 until then. */
    var crossedMs: Long = -1L

    /** Test-clock time (ms) the icon left the 5% grace window; -1 until then. */
    var windowEndMs: Long = -1L

    /** Test-clock time (ms) the prompt was resolved; -1 while pending. */
    var resolvedMs: Long = -1L

    var outcome: PromptOutcome = PromptOutcome.PENDING

    /** True when the patient was *already* in the right state at the centreline. */
    var matchedAtCrossing: Boolean = false

    /**
     * Time from the centreline to the frame that satisfied the cue (ms).
     * 0 when matched exactly at the centreline; -1 when never matched.
     */
    var reactionMs: Long = -1L

}

/**
 * One hand-tracking frame, recorded only while the run clock is advancing.
 *
 * @param tMs          test-clock time (ms) of the sample.
 * @param finger       finger of the block that was active at [tMs].
 * @param distanceNorm thumb-to-fingertip distance divided by the hand-size
 *                     reference (wrist → middle-finger MCP), so the numbers
 *                     are comparable across hand sizes. [Float.NaN] when no
 *                     hand was tracked.
 * @param state        debounced state at [tMs]; null when no hand was tracked.
 */
data class HandSample(
    val tMs: Long,
    val finger: Finger,
    val distanceNorm: Float,
    val state: RequiredState?,
) {
    val handPresent: Boolean
        get() = state != null && !distanceNorm.isNaN()
}

/**
 * Numbers that shape the game. Kept in one place so the results graph and the
 * gameplay agree, and so they can be re-tuned from the graph (the threshold
 * lines are drawn on it).
 */
object RhythmTuning {

    /**
     * Length of one finger round. The cue speed is **adaptive, not timed**: a
     * round only gets faster as the patient answers cues correctly, so two
     * people can play the same 30 s round at completely different speeds.
     */
    const val ROUND_DURATION_MS = 30_000L

    /** The block order: index → middle → ring → pinky. */
    val FINGERS: List<Finger> = listOf(Finger.INDEX, Finger.MIDDLE, Finger.RING, Finger.PINKY)

    /** Number of distinct finger rounds, each with its own instruction + result screen. */
    const val BLOCK_COUNT = 4

    /** Total play time across all rounds, i.e. the results graph's time axis. */
    const val TOTAL_DURATION_MS = ROUND_DURATION_MS * BLOCK_COUNT

    /** Play-clock time (ms) at which block [index] starts, for the results graph. */
    fun blockStartMs(index: Int): Long = index * ROUND_DURATION_MS

    /**
     * Distance between consecutive icons, as a fraction of screen width.
     * Constant for the whole run: the icons bunch up only if this is changed.
     */
    const val ICON_SPACING_FRAC = 0.30f

    // --- Adaptive cue speed ----------------------------------------------
    // The game always *starts* at START_INTERVAL_S and only speeds up as the
    // patient gets cues right, so a struggling player is never rushed and a
    // strong player is never bored. The four constants below are the whole
    // tuning surface — see intervalSecondsForLevel() / levelAfterCue().

    /** Seconds between cues at performance level 0 (the starting speed). */
    const val START_INTERVAL_S = 1.20f

    /** Seconds between cues at performance level 1 (the fastest the game ever goes). */
    const val END_INTERVAL_S = 0.45f

    /**
     * Fraction of the remaining headroom gained by each cue answered correctly.
     * Correct answers approach level 1 geometrically, so the first few hits
     * speed the game up noticeably and later ones add less and less
     * (`level ← level + (1 − level) × GAIN`) — the "backoff-adjacent" shape.
     *
     * 0.10 ⇒ ~22 consecutive hits to reach level 0.9, ~7 hits for 0.5.
     */
    const val LEVEL_GAIN_ON_CORRECT = 0.10f

    /**
     * Level multiplier applied for each missed cue (exponential backoff: a miss
     * eases the speed back down). 1f disables backing off, which makes the
     * speed a function of the *cumulative* correct count only.
     *
     * 0.85 ⇒ three misses in a row drop the level to ~61% of where it was.
     */
    const val LEVEL_BACKOFF_ON_MISS = 0.85f

    /** Performance level 0f..1f ⇒ seconds between cues. */
    fun intervalSecondsForLevel(level: Float): Float {
        val f = level.coerceIn(0f, 1f)
        // Geometric interpolation: the cue *rate* rises exponentially with the
        // level, which feels like a natural ramp (equal ratios, not equal steps).
        return START_INTERVAL_S * (END_INTERVAL_S / START_INTERVAL_S).pow(f)
    }

    /**
     * The performance level after a cue is resolved, from the level before it.
     * Correct answers nudge the level towards 1; misses back it off.
     */
    fun levelAfterCue(level: Float, correct: Boolean): Float = if (correct) {
        level + (1f - level) * LEVEL_GAIN_ON_CORRECT
    } else {
        (level * LEVEL_BACKOFF_ON_MISS).coerceIn(0f, 1f)
    }

    /**
     * Grace after the centreline, as a fraction of screen width. The cue counts
     * as correct when the finger is in the right state anywhere in
     * `[centreline, centreline + 5%]`; the icon passes the centreline at the
     * left edge of that window, so "match it by the line" is the intended
     * reading and the 5% is pure tolerance for tracking jitter and reaction
     * lag.
     */
    const val GRACE_FRAC = 0.05f

    // --- Thumb–finger distance thresholds (normalised units) -------------
    // Distance is `|thumbTip - fingertip| / |wrist - middleMCP|`, so it does
    // not depend on hand size. Typical adults: ~0.2–0.4 tapped to the thumb,
    // ~1.0–1.4 fully extended. The dead band between the two thresholds is
    // hysteresis: inside it the previous state is held, so a hand resting
    // mid-way does not flicker. Both lines are drawn on the results graph, so
    // they can be re-tuned from a session's trace.
    /** At or below this the finger counts as tapped to the thumb. */
    const val CLOSED_BELOW = 0.40f
    /** At or above this the finger counts as fully open. */
    const val OPEN_ABOVE = 0.70f

    // --- Hand tracking ---------------------------------------------------
    /**
     * No detection for this long ⇒ the hand counts as gone (tracker jitter
     * guard: MediaPipe drops the odd frame even on a steady hand). Once the
     * hand is gone the run pauses — icons freeze and the clock stops — rather
     * than scoring cues the patient had no chance to answer.
     */
    const val HAND_DEBOUNCE_MS = 400L

    /** Debounced state for a normalised distance, keeping [previous] inside the dead band. */
    fun stateFor(distanceNorm: Float, previous: RequiredState?): RequiredState = when {
        distanceNorm.isNaN() -> previous ?: RequiredState.CLOSED
        distanceNorm <= CLOSED_BELOW -> RequiredState.CLOSED
        distanceNorm >= OPEN_ABOVE -> RequiredState.OPEN
        // Inside the dead band: hold the previous state (default to closed).
        else -> previous ?: RequiredState.CLOSED
    }
}

/**
 * Summary of one finger's round, for the between-round screen (mirrors Game
 * 5's `RoundResultShower`).
 */
class BlockSummary(
    val finger: Finger,
    val correct: Int,
    val total: Int,
    val meanReactionMs: Double?,
) {
    val accuracy: Double get() = if (total == 0) 0.0 else correct * 100.0 / total

    companion object {
        fun of(finger: Finger, prompts: List<Prompt>): BlockSummary {
            val correct = prompts.count { it.outcome == PromptOutcome.CORRECT }
            val times = prompts.mapNotNull {
                if (it.reactionMs >= 0) it.reactionMs.toDouble() else null
            }
            return BlockSummary(
                finger = finger,
                correct = correct,
                total = prompts.size,
                meanReactionMs = if (times.isEmpty()) null else times.average(),
            )
        }
    }
}

/**
 * Everything the results screen needs: the prompt schedule with outcomes, the
 * raw distance trace, and how long the run was paused waiting for the hand.
 */
class RhythmSession(
    val durationMs: Long,
    val prompts: List<Prompt>,
    val samples: List<HandSample>,
    /** Total time (ms) the run spent frozen because the hand was not tracked. */
    val pausedMs: Long,
) {
    val total: Int get() = prompts.size

    val correctCount: Int get() = prompts.count { it.outcome == PromptOutcome.CORRECT }

    /** Headline score: percentage of prompts answered correctly in time. */
    val accuracy: Double get() = if (total == 0) 0.0 else correctCount * 100.0 / total

    /** Prompts already matched at the centreline (no grace needed). */
    val onTimeCount: Int
        get() = prompts.count { it.outcome == PromptOutcome.CORRECT && it.matchedAtCrossing }

    /** Per-finger accuracy as a percentage, or null when the finger had no prompts. */
    fun accuracyFor(finger: Finger): Double? {
        val forFinger = prompts.filter { it.finger == finger }
        if (forFinger.isEmpty()) return null
        return forFinger.count { it.outcome == PromptOutcome.CORRECT } * 100.0 / forFinger.size
    }

    /** Mean response time (ms) across prompts that were matched (may be 0 when on time). */
    val meanReactionMs: Double?
        get() {
            val times = prompts.mapNotNull { if (it.reactionMs >= 0) it.reactionMs.toDouble() else null }
            return if (times.isEmpty()) null else times.average()
        }

    /** Smallest normalised gap seen, i.e. how tightly the patient closed the fingers. */
    val minDistanceNorm: Float?
        get() = samples.filter { !it.distanceNorm.isNaN() }
            .minOfOrNull { abs(it.distanceNorm) }

    /** Largest normalised gap seen, i.e. how far the patient opened the fingers. */
    val maxDistanceNorm: Float?
        get() = samples.filter { !it.distanceNorm.isNaN() }
            .maxOfOrNull { abs(it.distanceNorm) }
}
