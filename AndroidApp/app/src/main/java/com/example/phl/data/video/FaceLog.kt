package com.example.phl.data.video

import java.io.File
import java.util.Locale

/**
 * Reads a `*.face.csv` sidecar (`elapsed_ms,face_present`, one row per
 * tick while the recording was active) and summarizes how much of the
 * (active) test the face was in frame.
 */
object FaceLog {

    fun readStats(file: File?): VideoSessionMetadata.FaceStats? {
        val f = file ?: return null
        if (!f.exists()) return null
        return try {
            var samples = 0
            var present = 0
            var lastElapsedMs = 0L
            f.forEachLine { line ->
                if (line.startsWith("elapsed_ms")) return@forEachLine
                val parts = line.split(',')
                if (parts.size != 2) return@forEachLine
                val elapsed = parts[0].toLongOrNull() ?: return@forEachLine
                samples += 1
                if (parts[1].trim().equals("true", ignoreCase = true)) present += 1
                lastElapsedMs = elapsed.coerceAtLeast(lastElapsedMs)
            }
            if (samples == 0) return null
            val totalSeconds = lastElapsedMs / 1000.0
            val presentSeconds = totalSeconds * present / samples
            val pct = present * 100.0 / samples
            VideoSessionMetadata.FaceStats(
                presentSeconds = presentSeconds,
                totalSeconds = totalSeconds,
                pct = pct,
            )
        } catch (e: Exception) {
            null
        }
    }

    /** Human summary used on the results panels. [timeNoun] e.g. "active test time". */
    fun summary(file: File?, timeNoun: String): String? {
        val stats = readStats(file) ?: return null
        return String.format(
            Locale.US,
            "Face in frame for %.1fs of %.1fs of %s (%.0f%%).",
            stats.presentSeconds, stats.totalSeconds, timeNoun, stats.pct
        )
    }
}
