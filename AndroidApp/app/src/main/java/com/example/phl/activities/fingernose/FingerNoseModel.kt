package com.example.phl.activities.fingernose

/**
 * Finger-to-Nose → Tablet — model and tuning constants.
 *
 * The patient sits back with the tablet on a table in front of them and holds
 * a hand out in front of the camera. Each trial asks them to do two things in
 * order:
 *
 *   1. **Touch their nose** with the index finger of the active hand.
 *   2. **Tap the moving target** on the screen with the same finger.
 *
 * The nose touch is measured from MediaPipe landmarks, not from the screen:
 * the app watches the distance between the pose model's nose landmark and the
 * hand model's index fingertip, scaled by the patient's inter-ocular distance
 * so it works at any distance from the tablet. The target itself is a
 * deliberately large touch target — what is scored is *where inside it* the
 * patient actually tapped, against a smaller (hidden) ideal radius, so we get
 * a real accuracy number without making the task frustrating.
 *
 * Two stages, one per hand (right hand first, then left), four targets per
 * stage — eight in all. Each stage opens with a short intro/summary screen
 * (which is also the pause for swapping hands) and then runs straight
 * through. The whole session is recorded as video, like the reading test.
 */

object FingerNoseTuning {
    /** Targets per hand. One hand is one stage. */
    const val TAPS_PER_HAND = 4

    /**
     * The stages of a session, in order — one hand each, right first
     * (dominant for most patients).
     */
    val STAGES: List<HandSide> = listOf(HandSide.RIGHT, HandSide.LEFT)

    /** Flat trial order: all of one stage's targets, then the next stage's. */
    val ORDER: List<HandSide> =
        STAGES.flatMap { side -> List(TAPS_PER_HAND) { side } }

    /** Targets in the whole session (stages × targets per hand). */
    val TRIAL_COUNT: Int get() = ORDER.size

    /** Which stage the trial at [trialIndex] belongs to. */
    fun stageOf(trialIndex: Int): Int = trialIndex / TAPS_PER_HAND

    /** Index of the first trial in [stage]. */
    fun firstTrialOf(stage: Int): Int = stage * TAPS_PER_HAND

    /** The visible, easy-to-hit touch target (dp). */
    const val VISIBLE_RADIUS_DP = 90f

    /**
     * The hidden ideal radius (dp). A tap inside this counts as "on target"
     * for scoring and is drawn only on the results screen, never during play.
     */
    const val IDEAL_RADIUS_DP = 30f

    /**
     * A nose touch is the index fingertip coming within this multiple of the
     * patient's inter-ocular distance (centre of eye to centre of eye). Kept
     * deliberately generous: the pose "nose" landmark sits a little behind the
     * fingertip, and the hand shakes. Tune from a real session's logged gap
     * range.
     */
    const val NOSE_TOUCH_FACTOR = 0.9f

    /**
     * Hysteresis: the fingertip must retreat past this multiple of the
     * inter-ocular distance before another nose touch can register, so one
     * touch cannot fire repeatedly while the hand trembles near the nose.
     */
    const val NOSE_RELEASE_FACTOR = 1.6f

    /** Landmark results older than this are treated as "nothing detected". */
    const val HAND_STALE_MS = 800L
    const val FACE_STALE_MS = 800L

    /** How far a target centre is kept from the screen edges (dp). */
    const val TARGET_MARGIN_DP = 150f
    const val TARGET_TOP_INSET_DP = 170f
    const val TARGET_BOTTOM_INSET_DP = 80f

    /** Main-thread UI/HUD refresh. */
    const val TICK_MS = 100L

    /** Mirror of the reading test's recording quality. */
    const val VIDEO_BIT_RATE_BPS = 8_000_000
}

/** Which hand the current trial asks the patient to use. */
enum class HandSide(val label: String, val possessive: String) {
    LEFT("Left hand", "left"),
    RIGHT("Right hand", "right");

    companion object {
        /** Parses a MediaPipe handedness label; null when unknown. */
        fun fromMediaPipe(categoryName: String?): HandSide? = when {
            categoryName == null -> null
            categoryName.equals("Left", ignoreCase = true) -> LEFT
            categoryName.equals("Right", ignoreCase = true) -> RIGHT
            else -> null
        }
    }
}

/** Colours shared by the game view, the results plot and the overlay. */
object FingerNosePalette {
    /** Armed target — the app's amber. */
    val ARMED: Int = 0xFFFFC167.toInt()

    /** Deprioritised (not yet armed) target. */
    val DIM: Int = 0x66FFFFFF

    val RIGHT_HAND: Int = 0xFFFFC167.toInt()
    val LEFT_HAND: Int = 0xFF7FD1C0.toInt()

    fun handColor(side: HandSide): Int = when (side) {
        HandSide.RIGHT -> RIGHT_HAND
        HandSide.LEFT -> LEFT_HAND
    }
}

/** One detected hand, reduced to what the activity needs on the main thread. */
class TrackedHand(
    val side: HandSide?,
    /** Index fingertip, normalised image coordinates (0..1). */
    val tipX: Float,
    val tipY: Float,
)

/** One completed trial. All pixel values are in game-view coordinates. */
class TrialResult(
    val index: Int,
    val side: HandSide,
    val targetX: Float,
    val targetY: Float,
    val tapX: Float,
    val tapY: Float,
    /** Distance from the tap to the target centre, in pixels. */
    val offsetPx: Float,
    /** Time from the registered nose touch to the target tap. */
    val reactionMs: Long,
    /** Nose-to-fingertip distance at the moment of the nose touch, in eye-widths. */
    val noseGapNorm: Float,
)

/**
 * Whole-session summary for the results screen: offsets per hand, how many
 * taps landed inside the hidden ideal radius, response times and the observed
 * nose-gap range (for re-tuning [FingerNoseTuning.NOSE_TOUCH_FACTOR]).
 */
class FingerNoseSession(
    val trials: List<TrialResult>,
    val visibleRadiusPx: Float,
    val idealRadiusPx: Float,
) {
    val total: Int get() = trials.size

    val meanOffsetPx: Float?
        get() = if (trials.isEmpty()) null else trials.map { it.offsetPx }.average().toFloat()

    fun meanOffsetPxFor(side: HandSide): Float? {
        val subset = trials.filter { it.side == side }
        return if (subset.isEmpty()) null else subset.map { it.offsetPx }.average().toFloat()
    }

    val meanReactionMs: Long?
        get() = if (trials.isEmpty()) null else trials.map { it.reactionMs }.average().toLong()

    fun meanReactionMsFor(side: HandSide): Long? {
        val subset = trials.filter { it.side == side }
        return if (subset.isEmpty()) null else subset.map { it.reactionMs }.average().toLong()
    }

    /** Taps inside the hidden ideal radius, as a fraction (0..1). */
    val onTargetFraction: Float
        get() = if (trials.isEmpty()) 0f
        else trials.count { it.offsetPx <= idealRadiusPx }.toFloat() / trials.size

    val minNoseGapNorm: Float?
        get() = trials.minOfOrNull { it.noseGapNorm }

    val maxNoseGapNorm: Float?
        get() = trials.maxOfOrNull { it.noseGapNorm }
}
