package com.example.phl.data.unity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Fallback capture (SCORE-DB §4.5): when a game has no typed entity yet,
 * the verbatim Unity JSON is stored here so no session is lost because a
 * mapping wasn't added. Records can be back-filled into a typed table later.
 */
@Entity(tableName = "raw_score_records")
data class RawScoreRecord(
    val sessionId: String, // UUID, minted on the device at session end
    val game: String,
    val startTime: Long, // epoch millis, UTC
    val endTime: Long, // epoch millis, UTC
    val scoreJson: String, // verbatim Unity JSON
    val synced: Boolean = false,
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0 // 0 = "generate" for INTEGER PRIMARY KEY; Room binds this default
)
