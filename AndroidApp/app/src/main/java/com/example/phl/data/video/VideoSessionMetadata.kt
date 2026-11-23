package com.example.phl.data.video

import com.google.gson.Gson

/**
 * Builds the small JSON document that travels with each recorded session to
 * the score server's media store (stored verbatim in `media_sessions.metadata`,
 * shown in the web UI). Keys are the cross-language contract with the server
 * UI; keep them camelCase.
 */
object VideoSessionMetadata {

    private val gson = Gson()

    data class FaceStats(
        val presentSeconds: Double,
        val totalSeconds: Double,
        val pct: Double,
    )

    fun json(
        testType: String,
        videoFileName: String,
        videoSizeBytes: Long,
        startTime: Long? = null,
        pattern: String? = null,
        plannedDurationSeconds: Long? = null,
        durationSeconds: Long,
        pausedSeconds: Long,
        face: FaceStats? = null,
    ): String {
        val map = linkedMapOf<String, Any>(
            "testType" to testType,
            "videoFile" to videoFileName,
            "videoSizeBytes" to videoSizeBytes,
            "durationSeconds" to durationSeconds,
            "pausedSeconds" to pausedSeconds,
        )
        if (startTime != null) map["startTime"] = startTime
        if (pattern != null) map["pattern"] = pattern
        if (plannedDurationSeconds != null) map["plannedDurationSeconds"] = plannedDurationSeconds
        if (face != null) {
            map["facePresentSeconds"] = face.presentSeconds
            map["faceTotalSeconds"] = face.totalSeconds
            map["facePresentPct"] = face.pct
        }
        return gson.toJson(map)
    }
}
