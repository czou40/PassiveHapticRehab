package com.example.phl.data.video

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query

@Dao
interface VideoSessionDao {

    @Insert
    suspend fun insert(record: VideoSessionRecord): Long

    @Query("SELECT * FROM video_sessions WHERE id = :id")
    suspend fun getById(id: Long): VideoSessionRecord?

    // Video sync: everything not yet confirmed by the server, oldest first.
    @Query("SELECT * FROM video_sessions WHERE synced = 0 ORDER BY startTime ASC, id ASC")
    suspend fun unsynced(): List<VideoSessionRecord>

    @Query(
        "UPDATE video_sessions SET synced = 1, syncTimestamp = :ts, localDeleted = :localDeleted " +
            "WHERE sessionId = :sessionId"
    )
    suspend fun markSynced(sessionId: String, ts: Long, localDeleted: Boolean = false)

    @Query("SELECT * FROM video_sessions ORDER BY startTime DESC, id DESC")
    suspend fun getAll(): List<VideoSessionRecord>
}
