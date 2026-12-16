package com.example.phl.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/**
 * Schedules video sync: a 15-minute periodic sweep of unsynced recordings
 * (network connected, exponential backoff) plus a one-shot trigger after
 * each finished eye-tracking/reading test so fresh recordings reach the
 * server promptly. Same shape as [ScoreSyncScheduler].
 */
object VideoSyncScheduler {

    const val PERIODIC_WORK_NAME = "video_sync_periodic"
    const val ONESHOT_WORK_NAME = "video_sync_after_test"

    private fun networkConstraints(): Constraints =
        Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

    fun schedulePeriodic(context: Context) {
        val request = PeriodicWorkRequestBuilder<VideoSyncWorker>(15, TimeUnit.MINUTES)
            .setConstraints(networkConstraints())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request
        )
    }

    fun triggerAfterTest(context: Context) {
        val request = OneTimeWorkRequestBuilder<VideoSyncWorker>()
            .setConstraints(networkConstraints())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            ONESHOT_WORK_NAME, ExistingWorkPolicy.REPLACE, request
        )
    }
}
