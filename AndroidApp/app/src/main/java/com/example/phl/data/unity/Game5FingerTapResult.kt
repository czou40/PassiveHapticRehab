package com.example.phl.data.unity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Game 5 (Finger Tapping - Speed) session result.
 *
 * One round per finger (index/middle/ring/pinkie): the number of taps the
 * patient completes in the round's fixed time window. Follows the
 * SCORE-DB.md entity template (one typed table per game).
 *
 * Score semantics (see SCORE-DB §6.3): the headline number is the average
 * tap count per round; it is a purely higher-is-better metric.
 */
@Entity(
    tableName = "game5_finger_tap_result",
    indices = [Index(value = ["sessionId"], unique = true)]
)
data class Game5FingerTapResult(
    val tapCounts: List<Double>,
    override val sessionId: String, // UUID, minted on the device at session end (SCORE-DB §6.2)
    override val startTime: Long, // epoch millis, UTC
    override val endTime: Long, // epoch millis, UTC
    @PrimaryKey(autoGenerate = true)
    override val id: Long = 0, // 0 = "generate" for INTEGER PRIMARY KEY; Room binds this default
    val synced: Boolean = false,      // true once POSTed to the score server (SCORE-DB §6.2)
    val syncTimestamp: Long = 0,      // epoch millis of the successful sync
) : IUnityGameResult {

    val numRounds: Int
        get() = tapCounts.size

    val averageTapCount: Double
        get() = if (tapCounts.isEmpty()) 0.0 else tapCounts.average()

    override val score: Double
        get() = averageTapCount

    override val maximizingScore: Double
        get() = averageTapCount

    override val minimizingScore: Double
        get() = 0.0
}
