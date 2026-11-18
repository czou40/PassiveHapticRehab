package com.example.phl.activities.eyetrack

import android.graphics.PointF
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Fixed movement patterns for the eye tracking test target.
 *
 * Each pattern maps a [progress] value in [0, 1] to a point in the unit
 * square (both x and y in [0, 1]); [EyeTrackingView] maps the unit square
 * onto the screen with padding.
 *
 * All patterns are constant (deterministic): every run of a pattern follows
 * exactly the same path, and each path starts and ends at the same fixed
 * point.
 */
enum class EyeTrackingPattern(val label: String) {

    /** One lap around a circle centred on the screen. */
    CIRCLE("Circle"),

    /** A lemniscate-style "8" lying on its side. */
    FIGURE_EIGHT("Figure Eight"),

    /** One lap around a square inscribed in the screen, clockwise. */
    SQUARE("Square"),

    /** Three repeated Z strokes between the four screen corners. */
    ZIG_ZAG("Zig Zag");

    /** Target position (unit square) at [progress] in [0, 1]. */
    fun position(progress: Float): PointF {
        val t = progress.coerceIn(0f, 1f)
        val twoPi = (2.0 * PI * t).toFloat()
        val fourPi = (4.0 * PI * t).toFloat()
        return when (this) {
            CIRCLE -> PointF(
                0.5f + 0.42f * cos(twoPi),
                0.5f + 0.42f * sin(twoPi)
            )

            FIGURE_EIGHT -> PointF(
                0.5f + 0.45f * sin(twoPi),
                0.5f + 0.45f * 0.5f * sin(fourPi)
            )

            SQUARE -> walkWaypoints(SQUARE_CORNERS, t, closed = true)
            ZIG_ZAG -> walkWaypoints(ZIG_ZAG_WAYPOINTS, t, closed = false)
        }
    }

    /**
     * Piecewise-linear position along a list of [points]. With [closed] true
     * the path is a loop (the last point connects back to the first).
     */
    private fun walkWaypoints(points: List<PointF>, t: Float, closed: Boolean): PointF {
        val n = points.size
        val segments = if (closed) n else n - 1
        // Cap just below [segments] so t = 1 lands exactly on the final
        // waypoint without wrapping into a phantom extra segment.
        val scaled = (t * segments).coerceIn(0f, segments - 1e-4f)
        val i = scaled.toInt()
        val local = scaled - i
        val a = points[i % n]
        val b = points[(i + 1) % n]
        return PointF(a.x + (b.x - a.x) * local, a.y + (b.y - a.y) * local)
    }

    companion object {
        // Inscribed square: top-left -> top-right -> bottom-right -> bottom-left.
        private val SQUARE_CORNERS = listOf(
            PointF(0.08f, 0.08f),
            PointF(0.92f, 0.08f),
            PointF(0.92f, 0.92f),
            PointF(0.08f, 0.92f)
        )

        // Repeated Z strokes: TL -> TR -> BL -> BR -> TL -> TR -> BL -> BR -> TL.
        // Not closed: it ends where it started, so [closed] must be false.
        private val ZIG_ZAG_WAYPOINTS = listOf(
            PointF(0.08f, 0.10f),
            PointF(0.92f, 0.10f),
            PointF(0.08f, 0.90f),
            PointF(0.92f, 0.90f),
            PointF(0.08f, 0.10f),
            PointF(0.92f, 0.10f),
            PointF(0.08f, 0.90f),
            PointF(0.92f, 0.90f),
            PointF(0.08f, 0.10f)
        )
    }
}
