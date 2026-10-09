package com.example.phl.data.unity

import com.google.gson.annotations.SerializedName

/**
 * Wire-format mirror of Unity's `Game1Score` (SCORE-DB §6.3): field names
 * must match Unity's `GameScore` JSON exactly (camelCase via Unity's
 * CustomContractResolver). Used only for deserialization; the typed
 * [ShoulderExtensionFlexionResult] entity is what gets persisted.
 */
data class Game1ScoreDto(
    @SerializedName("minAngles") val minAngles: List<Double>? = null,
    @SerializedName("maxAngles") val maxAngles: List<Double>? = null,
    @SerializedName("startTime") val startTime: Long? = null,
    @SerializedName("endTime") val endTime: Long? = null
)
