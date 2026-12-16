package com.example.phl.data.video

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * A recorded eye-tracking / reading-test session waiting for (or already
 * delivered to) the score server's media store.
 *
 * The video + face sidecar stay on the device even after sync (the server is
 * a replica, never the source of truth — same stance as the score tables).
 * `sessionId` (device-minted UUID) is the idempotency/resume key on the
 * server: re-POSTing an init for the same (patientId, sessionId) resumes the
 * same upload.
 *
 * [metadata] is a small JSON document (pattern, durations, face-presence
 * stats, file name) posted alongside the files — see
 * [com.example.phl.activities.eyetrack.VideoSessionMetadata].
 */
@Entity(
    tableName = "video_sessions",
    indices = [Index(value = ["sessionId"], unique = true)]
)
data class VideoSessionRecord(
    val sessionId: String, // UUID, minted on the device at test start
    val testType: String, // "EyeTracking" | "ReadingTest"
    val videoPath: String, // absolute path of the local MP4
    val faceLogPath: String?, // absolute path of the *.face.csv sidecar, if any
    val fileSizeBytes: Long,
    val startTime: Long, // epoch millis, UTC — test start (face confirmed)
    val endTime: Long, // epoch millis, UTC — test end
    val metadataJson: String, // device-supplied JSON, uploaded verbatim
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0, // 0 = "generate" for INTEGER PRIMARY KEY; Room binds this default
    val synced: Boolean = false, // true once the server confirmed the upload
    val syncTimestamp: Long = 0, // epoch millis of the successful sync
    val localDeleted: Boolean = false, // true when the local file is gone; the row
                                       // is skipped by sync (server is the archive)
)
