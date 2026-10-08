package com.example.phl.data.unity

import com.google.gson.annotations.SerializedName

/**
 * Wire-format mirror of Unity's `Game5Score` (SCORE-DB §6.3): field names
 * must match Unity's `GameScore` JSON exactly (camelCase via Unity's
 * CustomContractResolver). Used only for deserialization; the typed
 * [Game5FingerTapResult] entity is what gets persisted.
 */
data class Game5ScoreDto(
    val game: String? = null,
    val numRounds: Int = 0,
    val score: Int = 0,
    val startTime: Long = -1,
    val endTime: Long = -1,
    @SerializedName("fingerTapCount")
    val fingerTapCount: List<Double>? = null
)
