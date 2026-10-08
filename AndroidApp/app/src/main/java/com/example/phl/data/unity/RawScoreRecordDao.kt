package com.example.phl.data.unity

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query

@Dao
interface RawScoreRecordDao {

    @Insert
    suspend fun insert(record: RawScoreRecord): Long

    @Query("SELECT * FROM raw_score_records WHERE synced = 0 ORDER BY endTime")
    suspend fun unsynced(): List<RawScoreRecord>

    @Query("UPDATE raw_score_records SET synced = 1 WHERE sessionId = :sid")
    suspend fun markSynced(sid: String): Int
}
