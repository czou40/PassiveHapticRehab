package com.example.phl.data.unity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "shoulder_extension_flexion_result",
    indices = [Index(value = ["sessionId"], unique = true)]
)
data class ShoulderExtensionFlexionResult(
    val minAngles: List<Double>,
    val maxAngles: List<Double>,
    override val sessionId: String, // UUID, minted on the device (SCORE-DB §6.2)
    override val startTime: Long, // Assuming start time is in milliseconds
    override val endTime: Long, // Assuming end time is in milliseconds
    @PrimaryKey(autoGenerate = true)
    override val id: Long = 0, // 0 = "generate" for INTEGER PRIMARY KEY; Room binds this default
    val synced: Boolean = false,         // true once POSTed to the score server (SCORE-DB §6.2)
    val syncTimestamp: Long = 0,         // epoch millis of the successful sync
) : IUnityGameResult {

    init {
        // Ensure minimumAngles and maximumAngles are the same size
        require(minAngles.size == maxAngles.size) { "minimumAngles and maximumAngles must be of the same size" }
    }

    val numRounds: Int
        get() = minAngles.size

    val averageMinAngle: Double
        get() = minAngles.average()

    val averageMaxAngle: Double
        get() = maxAngles.average()

    val rangeOfMotion: Double
        get() = averageMaxAngle - averageMinAngle

    override val score: Double
        get() = rangeOfMotion

    override val maximizingScore: Double
        get() = averageMaxAngle

    override val minimizingScore: Double
        get() = averageMinAngle
}
