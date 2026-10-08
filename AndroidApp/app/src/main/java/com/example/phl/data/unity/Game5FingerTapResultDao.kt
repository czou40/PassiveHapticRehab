package com.example.phl.data.unity

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query

@Dao
interface Game5FingerTapResultDao : BaseUnityGameResultDao<Game5FingerTapResult> {

    @Insert
    override suspend fun insert(result: Game5FingerTapResult): Long

    @Query("SELECT * FROM game5_finger_tap_result WHERE endTime BETWEEN :from AND :to ORDER BY endTime")
    suspend fun queryBetween(from: Long, to: Long): List<Game5FingerTapResult>

    @Query("SELECT * FROM game5_finger_tap_result WHERE id = :id")
    suspend fun getById(id: Long): Game5FingerTapResult?

    @Query("SELECT * FROM game5_finger_tap_result ORDER BY endTime DESC")
    suspend fun getAll(): List<Game5FingerTapResult>
}
