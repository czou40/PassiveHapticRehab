package com.example.phl.sync

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.phl.BuildConfig
import com.example.phl.data.AppDatabase
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Score sync worker (SCORE-DB §6.2): collects all unsynced typed game rows,
 * POSTs them as one idempotent batch to the score server, and marks them
 * synced on success.
 *
 * Failure policy ("server issues just skip syncing"):
 * - network errors / 5xx -> [Result.retry] (exponential backoff; the next
 *   periodic run picks it up again, records stay unsynced)
 * - 4xx -> [Result.failure] (retries won't help: bad data or token)
 * Local rows are never deleted (offline-first; the server is a replica).
 */
class ScoreSyncWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val db = AppDatabase.getInstance(applicationContext)
        val shoulders = db.shoulderExtensionFlexionResultDao().unsynced()
        val taps = db.game5FingerTapResultDao().unsynced()

        val batch = ScoreBatchBuilder.build(
            shoulders, taps,
            deviceModel = Build.MODEL,
            appVersion = BuildConfig.VERSION_NAME
        ) ?: return Result.success() // nothing to sync

        Log.i(TAG, "Syncing ${batch.records.size} score record(s) to ${SyncConfig.SERVER_URL}/v1/scores")

        val request = Request.Builder()
            .url("${SyncConfig.SERVER_URL}/v1/scores")
            .header("Authorization", "Bearer ${SyncConfig.token}")
            .post(ScoreBatchBuilder.toJson(batch).toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { response ->
                    when {
                        response.isSuccessful -> {
                            val now = System.currentTimeMillis()
                            shoulders.forEach {
                                db.shoulderExtensionFlexionResultDao().markSynced(it.sessionId, now)
                            }
                            taps.forEach { db.game5FingerTapResultDao().markSynced(it.sessionId, now) }
                            Log.i(TAG, "Synced ${batch.records.size} record(s); server response: ${response.body?.string().orEmpty()}")
                            Result.success()
                        }
                        response.code in 400..499 -> {
                            // Client errors won't heal by retrying the same body.
                            Log.e(TAG, "Server rejected batch (HTTP ${response.code}): ${response.body?.string()}")
                            Result.failure()
                        }
                        else -> {
                            Log.w(TAG, "Server error HTTP ${response.code}; will retry")
                            Result.retry()
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Score sync failed, will retry: ${e.message}")
                Result.retry()
            }
        }
    }

    companion object {
        private const val TAG = "ScoreSyncWorker"
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
        private val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
