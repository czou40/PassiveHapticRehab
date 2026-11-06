package com.example.phl.data.unity

import androidx.room.PrimaryKey

interface IUnityGameResult {
    val id: Long
    val sessionId: String   // UUID, minted on the device (SCORE-DB §6.2); the sync idempotency key
    val startTime: Long
    val endTime: Long
    val score: Double
    val maximizingScore: Double
    val minimizingScore: Double
}